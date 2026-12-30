// Prices, buying and selling, and the refused-mods list.
import { allowGame, leastTrusted, vouchedBy, vouchedByVault } from "../auth";
import { forwardLookup, reverseLookup } from "../catalog";
import type { Db } from "../db";
import { computeTier, hasCapacity, maxTradeQuantity, safeAdd, safeMultiply } from "../economy";
import { field, HttpError, invalidBody, isInteger, isString, json, readObject } from "../http";
import type { ItemRow } from "../model";
import { requestKey } from "../requestkey";
import type { Ctx, Route } from "../router";
import { checkSellLimit } from "../selllimit";
import { balance, changeBalance, slots, usedSlots } from "./account";
import { createItem } from "./inventory";

interface Listing {
  category: string;
  subcategory: string;
  sell_price: number;
  buy_price: number;
}

function findListing(db: Db, gameId: string, subcategory: string, missing: string): Listing {
  const listing = db.first<Listing>("SELECT * FROM shop_listings WHERE game_id = ? AND subcategory = ?", gameId, subcategory);
  if (!listing) throw new HttpError(400, missing);
  return listing;
}

/** A listing the shop buys back. A sell price of 0 marks one it only sells. */
function findSellable(db: Db, gameId: string, subcategory: string): Listing {
  const listing = findListing(db, gameId, subcategory, "item not sellable");
  if (listing.sell_price === 0) throw new HttpError(400, "item not sellable");
  return listing;
}

function prices({ db, params }: Ctx): Response {
  const listings = db.all<Listing & { native_item_id: string | null }>(
    `SELECT l.category, l.subcategory, l.sell_price, l.buy_price, m.native_item_id
     FROM shop_listings l LEFT JOIN game_item_mappings m
       ON m.game_id = l.game_id AND m.category = l.category AND m.subcategory = l.subcategory AND COALESCE(m.material, '') = ''
     WHERE l.game_id = ? ORDER BY l.subcategory`,
    params.gameId,
  );
  return json(
    listings.map((l) => ({
      category: l.category,
      subcategory: l.subcategory,
      sellPrice: l.sell_price,
      buyPrice: l.buy_price,
      nativeItemId: l.native_item_id || undefined,
    })),
  );
}

/**
 * Runs one trade in a transaction and answers the new balance. `itemField` is
 * the body field that names the item. A trade that throws changes nothing.
 */
async function trade(
  { request, db, tx, caller, params }: Ctx,
  itemField: "subcategory" | "nativeItemId",
  work: (gameId: string, playerId: string, item: string, quantity: number) => number,
): Promise<Response> {
  const gameId = params.gameId!;
  const { playerId } = caller!;
  allowGame(caller!, gameId);
  const body = await readObject(request);
  const item = field(body, itemField, isString) ?? "";
  const quantity = field(body, "quantity", isInteger) ?? 0;
  if (quantity < 1 || quantity > maxTradeQuantity) throw invalidBody();
  const key = requestKey(request, { [itemField]: item, quantity });
  return tx(() => {
    const replay = key?.replay(db, playerId);
    if (replay) return replay;
    const response = { balance: work(gameId, playerId, item, quantity) };
    key?.record(db, playerId, response);
    return json(response);
  });
}

function payout(listing: Listing, quantity: number): number {
  const coins = safeMultiply(listing.sell_price, quantity);
  if (coins === undefined) throw new HttpError(400, "sale payout is too large");
  return coins;
}

function buy(ctx: Ctx): Promise<Response> {
  const { db } = ctx;
  return trade(ctx, "subcategory", (gameId, playerId, subcategory, quantity) => {
    const listing = findListing(db, gameId, subcategory, "item not buyable");
    const cost = safeMultiply(listing.buy_price, quantity);
    if (cost === undefined) throw new HttpError(400, "purchase cost is too large");
    if (balance(db, playerId) < cost) throw new HttpError(400, "insufficient balance");
    const after = changeBalance(db, playerId, -cost, "shop_buy", vouchedByVault, { gameId, subcategory, quantity });

    // Every purchase of a subcategory mints the same item, so they stack.
    const origin = `shop:${subcategory}`;
    const existing = db.first<ItemRow>(
      `SELECT * FROM canonical_items
       WHERE owner_id = ? AND origin_game = ? AND origin_item_id = ? AND vouched_by = ? AND vault_state = 'Stored' LIMIT 1`,
      playerId,
      gameId,
      origin,
      vouchedByVault,
    );
    if (existing) {
      const total = safeAdd(existing.quantity, quantity);
      if (total === undefined) throw new HttpError(500, "failed to stack purchased item");
      db.run("UPDATE canonical_items SET quantity = ? WHERE id = ?", total, existing.id);
      return after;
    }

    const available = slots(db, playerId);
    if (available === undefined) throw new HttpError(500, "failed to load capacity");
    if (!hasCapacity(usedSlots(db, playerId), available)) throw new HttpError(400, "vault full");
    const mapping = reverseLookup(db, gameId, listing.category, listing.subcategory, null);
    createItem(db, {
      owner_id: playerId,
      category: listing.category,
      subcategory: listing.subcategory,
      tier: mapping ? computeTier(mapping.base_tier, []) : 1,
      material: null,
      stats_json: "{}",
      quantity,
      origin_game: gameId,
      origin_item_id: origin,
      tags_json: "[]",
      vouched_by: vouchedByVault,
    });
    return after;
  });
}

function sell(ctx: Ctx): Promise<Response> {
  const { db } = ctx;
  return trade(ctx, "subcategory", (gameId, playerId, subcategory, quantity) => {
    const listing = findSellable(db, gameId, subcategory);
    const items = db.all<Pick<ItemRow, "id" | "quantity" | "vouched_by">>(
      `SELECT id, quantity, vouched_by FROM canonical_items
       WHERE owner_id = ? AND subcategory = ? AND origin_game = ? AND vault_state = 'Stored' ORDER BY created_at`,
      playerId,
      subcategory,
      gameId,
    );
    let needed = quantity;
    // The payout is one sum, so it is only as trusted as the least trusted row it draws on.
    let source: string = vouchedByVault;
    for (const item of items) {
      if (needed <= 0) break;
      const take = Math.min(item.quantity, needed);
      if (take < item.quantity) db.run("UPDATE canonical_items SET quantity = ? WHERE id = ?", item.quantity - take, item.id);
      else db.run("DELETE FROM canonical_items WHERE id = ?", item.id);
      needed -= take;
      source = leastTrusted(source, item.vouched_by);
    }
    if (needed > 0) throw new HttpError(400, "insufficient quantity in vault");
    const coins = payout(listing, quantity);
    checkSellLimit(db, playerId, quantity, coins, false);
    return changeBalance(db, playerId, coins, "shop_sell", source, { gameId, subcategory, quantity });
  });
}

/** Sells a stack straight from the game. It never becomes a vault item. */
function sellDirect(ctx: Ctx): Promise<Response> {
  const { db, caller } = ctx;
  return trade(ctx, "nativeItemId", (gameId, playerId, nativeItemId, quantity) => {
    const mapping = forwardLookup(db, gameId, nativeItemId);
    if (!mapping) throw new HttpError(400, "unsupported item");
    const listing = findSellable(db, gameId, mapping.subcategory);
    const { subcategory } = mapping;
    const coins = payout(listing, quantity);
    checkSellLimit(db, playerId, quantity, coins, true);
    return changeBalance(db, playerId, coins, "shop_sell_direct", vouchedBy(caller!), {
      gameId,
      subcategory,
      quantity,
    });
  });
}

/**
 * Mods an adapter turns itself off beside, unless an administrator has
 * unblocked them, by game. The Stardew adapter ships the same list in
 * Core/MidDaySaveMods.cs.
 */
export const refusedMods: Record<string, { id: string; name: string; reason: string }[]> = {
  stardew: [
    {
      id: "DLX.QuickSave",
      name: "Quick Save",
      reason: "Saves during the day on a key press, and can load that save again.",
    },
    {
      id: "tbonehunter.QuickSaveAutomated",
      name: "QuickSave Automated",
      reason: "Makes Quick Save save on a timer during the day.",
    },
    {
      id: "NoobSama101.MultiSaveCheckpoint",
      name: "Multi Save Checkpoint (Standard)",
      reason: "Runs the game's own save during the day on a key press.",
    },
    {
      id: "NoobSama101.MultiSaveCheckpointQuickSaveEdition",
      name: "Multi Save Checkpoint (QuickSave Edition)",
      reason: "Makes checkpoints with Quick Save, which saves during the day.",
    },
    {
      id: "Omegasis.SaveAnywhere",
      name: "Save Anywhere (and Redux)",
      reason: "Saves at almost any time without going to bed.",
    },
  ],
};

/** A game's refused mods, each with whether it is blocked now. */
export function modSettings(db: Db, gameId: string) {
  const unblocked = new Set(
    db.all<{ mod_id: string }>("SELECT mod_id FROM unblocked_mods WHERE game_id = ?", gameId).map((row) => row.mod_id),
  );
  const mods = Object.hasOwn(refusedMods, gameId) ? refusedMods[gameId]! : [];
  return mods.map((mod) => ({ ...mod, blocked: !unblocked.has(mod.id) }));
}

export const routes: Route[] = [
  { method: "GET", surface: "player", path: "/api/shop/:gameId", access: "public", handler: prices },
  { method: "POST", surface: "player", path: "/api/shop/:gameId/buy", access: "player", handler: buy },
  { method: "POST", surface: "player", path: "/api/shop/:gameId/sell", access: "player", handler: sell },
  { method: "POST", surface: "player", path: "/api/shop/:gameId/sell-direct", access: "player", handler: sellDirect },
  {
    method: "GET",
    surface: "player",
    path: "/api/mods/:gameId",
    access: "public",
    handler: ({ db, params }) => json(modSettings(db, params.gameId!)),
  },
];
