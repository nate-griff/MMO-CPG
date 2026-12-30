// Listing items, and importing, previewing and holding what a game reports.
import { allowGame, vouchedBy, type Caller } from "../auth";
import { forwardLookup, reverseLookup, type Mapping } from "../catalog";
import type { Db } from "../db";
import { computeTier, hasCapacity, maxTradeQuantity, safeAdd } from "../economy";
import { asObject, field, HttpError, isInteger, isString, json, list, readObject } from "../http";
import { toItem, type Item, type ItemRow } from "../model";
import { requestKey } from "../requestkey";
import type { Ctx, Route } from "../router";
import { slots, usedSlots } from "./account";

const maxImportItems = 64;
/** Locked items use no vault slots, so nothing else bounds them. */
const maxHeldItems = 64;
/** The highest enchantment level Minecraft accepts. */
const maxStoredEnchantLevel = 255;
/** A game's item data is stored as reported, so its size is bounded. */
const maxEnchantments = 64;
const maxEnchantIdLength = 256;

const tooMuchData = (item: ReportedItem) =>
  item.enchantments.length > maxEnchantments || item.enchantments.some((e) => e.id.length > maxEnchantIdLength);

interface ReportedItem {
  nativeItemId: string;
  quantity: number;
  currentDurability?: number;
  maxDurability?: number;
  enchantments: { id: string; level: number }[];
}

interface Batch {
  gameId: string;
  items: ReportedItem[];
}

interface Rejection {
  nativeItemId: string;
  reason: string;
}

export type NewItem = Pick<
  ItemRow,
  | "owner_id"
  | "category"
  | "subcategory"
  | "tier"
  | "material"
  | "stats_json"
  | "quantity"
  | "origin_game"
  | "origin_item_id"
  | "tags_json"
  | "vouched_by"
>;

/** Mints a Stored item, or a Locked one that `lockedFrom` may still hold. */
export function createItem(db: Db, item: NewItem, lockedFrom?: string): ItemRow {
  return db.first<ItemRow>(
    `INSERT INTO canonical_items
       (id, owner_id, category, subcategory, tier, material, stats_json, quantity, origin_game, origin_item_id, tags_json,
        vouched_by, vault_state, checked_out_to_game_id)
     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING *`,
    crypto.randomUUID(),
    item.owner_id,
    item.category,
    item.subcategory,
    item.tier,
    item.material,
    item.stats_json,
    item.quantity,
    item.origin_game,
    item.origin_item_id,
    item.tags_json,
    item.vouched_by,
    lockedFrom === undefined ? "Stored" : "Locked",
    lockedFrom ?? null,
  )!;
}

/** Turns an unexpected error into a 500 with this message. It still throws, so a transaction rolls back. */
function orFail<T>(message: string, work: () => T): T {
  try {
    return work();
  } catch (error) {
    if (error instanceof HttpError) throw error;
    console.error(`${message}: ${error instanceof Error ? error.stack : error}`);
    throw new HttpError(500, message);
  }
}

function myItems({ db, url, caller }: Ctx): Response {
  const rows = db.all<ItemRow>(
    "SELECT * FROM canonical_items WHERE owner_id = ? AND vault_state != 'Consumed' ORDER BY created_at",
    caller!.playerId,
  );
  const items = orFail("failed to convert items", () => rows.map(toItem));
  const gameId = url.searchParams.get("gameId");
  if (!gameId) return json(items);
  const names = new Map<string, string | undefined>();
  return json(
    items.map((item) => {
      const shape = JSON.stringify([item.category, item.subcategory, item.material]);
      if (!names.has(shape)) {
        names.set(shape, reverseLookup(db, gameId, item.category, item.subcategory, item.material)?.native_item_id);
      }
      return { ...item, nativeItemId: names.get(shape) || undefined };
    }),
  );
}

async function readBatch(request: Request, caller: Caller): Promise<Batch> {
  const body = await readObject(request);
  const batch: Batch = {
    gameId: field(body, "gameId", isString) ?? "",
    items: list(body, "items").map((value) => {
      const item = asObject(value);
      return {
        nativeItemId: field(item, "nativeItemId", isString) ?? "",
        quantity: field(item, "quantity", isInteger) ?? 0,
        currentDurability: field(item, "currentDurability", isInteger),
        maxDurability: field(item, "maxDurability", isInteger),
        enchantments: list(item, "enchantments").map((value) => {
          const enchantment = asObject(value);
          return { id: field(enchantment, "id", isString) ?? "", level: field(enchantment, "level", isInteger) ?? 0 };
        }),
      };
    }),
  };
  allowGame(caller, batch.gameId);
  if (batch.items.length > maxImportItems) {
    throw new HttpError(400, `too many items in one import request (max ${maxImportItems})`);
  }
  return batch;
}

/** The vault row for one item a game reported. */
function reportedItem(caller: Caller, gameId: string, item: ReportedItem, mapping: Mapping): NewItem {
  const stats: { durability?: number } = {};
  if (item.currentDurability !== undefined && item.maxDurability !== undefined && item.maxDurability > 0) {
    stats.durability = Math.min(Math.max(item.currentDurability / item.maxDurability, 0), 1);
  }
  // The tags keep the levels the item really has, because a claim rebuilds the
  // item from them. Only the tier is capped.
  const tags = item.enchantments.map(
    ({ id, level }) => `enchant:${id}:${Math.min(Math.max(level, 0), maxStoredEnchantLevel)}`,
  );
  return {
    owner_id: caller.playerId,
    category: mapping.category,
    subcategory: mapping.subcategory,
    tier: computeTier(mapping.base_tier, item.enchantments.map((e) => e.level)),
    material: mapping.material || null,
    stats_json: JSON.stringify(stats),
    quantity: Math.max(item.quantity, 1),
    origin_game: gameId,
    origin_item_id: item.nativeItemId,
    tags_json: JSON.stringify(tags),
    vouched_by: vouchedBy(caller),
  };
}

/** The player's oldest item of the same shape and source in this state. */
function sameShape(db: Db, item: NewItem, state: "Stored" | "CheckedOut"): ItemRow | undefined {
  return db.first<ItemRow>(
    `SELECT * FROM canonical_items
     WHERE owner_id = ? AND category = ? AND subcategory = ? AND tier = ? AND COALESCE(material, '') = COALESCE(?, '')
       AND stats_json = ? AND tags_json = ? AND origin_game = ? AND vouched_by = ? AND vault_state = ?
     ORDER BY created_at LIMIT 1`,
    item.owner_id,
    item.category,
    item.subcategory,
    item.tier,
    item.material,
    item.stats_json,
    item.tags_json,
    item.origin_game,
    item.vouched_by,
    state,
  );
}

/**
 * Stacks one item onto a matching row, or mints a new one if there is room.
 * Returns the reason if it is refused, having written nothing. Call it inside a
 * transaction. `stillInGame` marks a preview, where refusing loses nothing.
 */
function importOne(db: Db, caller: Caller, gameId: string, item: ReportedItem, stillInGame = false): Item | string {
  const mapping = forwardLookup(db, gameId, item.nativeItemId);
  if (!mapping) return "unsupported item";
  if (item.quantity > maxTradeQuantity) return "quantity too large";
  if (tooMuchData(item)) return "too much item data";
  const row = reportedItem(caller, gameId, item, mapping);
  // An item with durability is a tool, weapon or armor piece, which never stacks.
  const stackable = mapping.max_durability === null;

  const existing = stackable ? sameShape(db, row, "Stored") : undefined;
  if (existing) {
    const quantity = safeAdd(existing.quantity, row.quantity);
    if (quantity === undefined) throw new Error(`stacking an import onto item ${existing.id} would overflow its quantity`);
    db.run("UPDATE canonical_items SET quantity = ? WHERE id = ?", quantity, existing.id);
    return toItem({ ...existing, quantity });
  }

  const available = slots(db, caller.playerId);
  if (available === undefined) throw new Error(`player ${caller.playerId} has no vault capacity`);
  if (!hasCapacity(usedSlots(db, caller.playerId), available)) {
    // The stack a preview matched can be checked out before the import lands,
    // after the items have left the game. Refusing them then would lose them,
    // so the import makes one row past the limit.
    if (!stackable || stillInGame || !sameShape(db, row, "CheckedOut")) return "vault full";
  }
  return toItem(createItem(db, row));
}

async function previewImport({ request, db, dryRun, caller }: Ctx): Promise<Response> {
  const { gameId, items } = await readBatch(request, caller!);
  // One transaction for the batch, so that capacity and stacking add up across items.
  const results = orFail("failed to preview import", () =>
    dryRun(() =>
      items.map((item, index) => {
        const result = importOne(db, caller!, gameId, item, true);
        const verdict = { index, nativeItemId: item.nativeItemId };
        return typeof result === "string" ? { ...verdict, accepted: false, reason: result } : { ...verdict, accepted: true };
      }),
    ),
  );
  return json({ results });
}

async function importItems({ request, db, tx, caller }: Ctx): Promise<Response> {
  const batch = await readBatch(request, caller!);
  const key = requestKey(request, batch);
  const imported: Item[] = [];
  const rejected: Rejection[] = [];
  const add = (item: ReportedItem) => {
    const result = importOne(db, caller!, batch.gameId, item);
    if (typeof result === "string") rejected.push({ nativeItemId: item.nativeItemId, reason: result });
    else imported.push(result);
  };
  return orFail("failed to import item", () => {
    if (!key) {
      // One transaction each: a fault keeps the items before it.
      for (const item of batch.items) tx(() => add(item));
      return json({ imported, rejected });
    }
    return tx(() => {
      const replay = key.replay(db, caller!.playerId);
      if (replay) return replay;
      batch.items.forEach(add);
      const response = { imported, rejected };
      if (imported.length > 0) key.record(db, caller!.playerId, response);
      return json(response);
    });
  });
}

/**
 * Records items that may or may not have left the game: the adapter could not
 * confirm it. Each becomes a Locked row of its own for an administrator to
 * return or discard. Capacity is not checked, because refusing would lose it.
 */
async function holdItems({ request, db, tx, caller }: Ctx): Promise<Response> {
  const batch = await readBatch(request, caller!);
  const { playerId } = caller!;
  const key = requestKey(request, batch);
  const held: Item[] = [];
  const rejected: Rejection[] = [];
  const response = orFail("failed to hold item", () =>
    tx(() => {
      const replay = key?.replay(db, playerId);
      if (replay) return replay;
      const { locked } = db.first<{ locked: number }>(
        "SELECT COUNT(*) AS locked FROM canonical_items WHERE owner_id = ? AND vault_state = 'Locked'",
        playerId,
      )!;
      for (const item of batch.items) {
        const reject = (reason: string) => rejected.push({ nativeItemId: item.nativeItemId, reason });
        const mapping = forwardLookup(db, batch.gameId, item.nativeItemId);
        if (!mapping) reject("unsupported item");
        else if (item.quantity > maxTradeQuantity) reject("quantity too large");
        else if (tooMuchData(item)) reject("too much item data");
        else if (locked + held.length >= maxHeldItems) reject("too many locked items");
        else held.push(toItem(createItem(db, reportedItem(caller!, batch.gameId, item, mapping), batch.gameId)));
      }
      const answer = { held, rejected };
      if (held.length > 0) key?.record(db, playerId, answer);
      return json(answer);
    }),
  );
  for (const item of held) {
    console.log(`holding item ${item.id} for player ${playerId}: its removal from ${batch.gameId} was not confirmed`);
  }
  return response;
}

const player = { surface: "player", access: "player" } as const;

export const routes: Route[] = [
  { ...player, method: "GET", path: "/api/players/me/items", handler: myItems },
  { ...player, method: "POST", path: "/api/players/me/items/import", handler: importItems },
  { ...player, method: "POST", path: "/api/players/me/items/import/preview", handler: previewImport },
  { ...player, method: "POST", path: "/api/players/me/items/import/hold", handler: holdItems },
];
