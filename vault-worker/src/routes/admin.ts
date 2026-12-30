// The administrator's settings: economy, item catalog, shop prices, locked
// items, game servers and refused mods. Every change goes in the admin log.
import { changedFields, changedRows, logAdmin } from "../adminlog";
import { pruneSharedList, sharedList, type ItemName, type Mapping } from "../catalog";
import { coinLoops, type Price } from "../coinloops";
import type { Db } from "../db";
import type { EconomyConfig } from "../economy";
import { newToken, sha256Hex } from "../hash";
import { asObject, empty, field, HttpError, invalidBody, isInteger, isString, json, parseJson, readObject, readText } from "../http";
import type { ItemRow } from "../model";
import type { Ctx, Route } from "../router";
import { rfc3339 } from "../time";
import { modSettings, refusedMods } from "./shop";

const admin = { surface: "admin", access: "admin" } as const;
const bad = (message: string) => new HttpError(400, message);
const blank = (value: string) => value.trim() === "";

// Full replaces. A save carries the ETag of the copy it was made from, so that
// two administrators cannot silently undo each other. A save without If-Match
// overwrites. The ETag is a hash of the answer, so any change to it shows.

const etagOf = (value: unknown) => `"${sha256Hex(JSON.stringify(value))}"`;
const tagged = (value: unknown) => json(value, 200, { ETag: etagOf(value) });

function checkIfMatch(request: Request, current: unknown, staleMessage: string): void {
  const header = (request.headers.get("If-Match") ?? "").trim();
  if (header === "" || header === "*") return;
  const etag = etagOf(current);
  // A compressing proxy may have turned "x" into W/"x".
  if (header.split(",").some((candidate) => candidate.trim().replace(/^W\//, "") === etag)) return;
  throw new HttpError(409, staleMessage);
}

/** The body as a list of rows. Like Go's decoder, a null row is an empty one. */
async function readRows<T>(request: Request, read: (row: Record<string, unknown>) => T): Promise<T[]> {
  const body = parseJson(await readText(request));
  // A null must not read as an empty list, which would clear every row.
  if (body === null) throw bad("request body must be a list");
  if (!Array.isArray(body)) throw invalidBody();
  return body.map((row) => read(asObject(row)));
}

// Economy config

interface ShopPrice {
  subcategory: string;
  sell_price: number;
}

function loadConfig(db: Db) {
  const row = db.first<EconomyConfig>("SELECT * FROM economy_config WHERE id = 1")!;
  return {
    startingSlots: row.starting_slots,
    slotsPerBand: row.slots_per_band,
    bandBaseCost: row.band_base_cost,
    bandGrowthPercent: row.band_growth_percent,
    maxSlots: row.max_slots,
    sellItemsPerMinute: row.sell_items_per_minute,
    sellItemsPerHour: row.sell_items_per_hour,
    sellCoinsPerHour: row.sell_coins_per_hour,
  };
}

async function putConfig(ctx: Ctx): Promise<Response> {
  const body = await readObject(ctx.request);
  const number = (name: string) => field(body, name, isInteger) ?? 0;
  // A save that does not name a selling limit keeps it.
  const current = loadConfig(ctx.db);
  const limit = (name: "sellItemsPerMinute" | "sellItemsPerHour" | "sellCoinsPerHour") =>
    field(body, name, isInteger) ?? current[name];
  const config = {
    startingSlots: number("startingSlots"),
    slotsPerBand: number("slotsPerBand"),
    bandBaseCost: number("bandBaseCost"),
    bandGrowthPercent: number("bandGrowthPercent"),
    maxSlots: number("maxSlots"),
    sellItemsPerMinute: limit("sellItemsPerMinute"),
    sellItemsPerHour: limit("sellItemsPerHour"),
    sellCoinsPerHour: limit("sellCoinsPerHour"),
  };
  if (
    config.startingSlots < 1 ||
    config.slotsPerBand < 1 ||
    config.bandBaseCost < 1 ||
    config.bandGrowthPercent < 0 ||
    config.maxSlots < config.startingSlots ||
    config.sellItemsPerMinute < 1 ||
    config.sellItemsPerHour < config.sellItemsPerMinute ||
    config.sellCoinsPerHour < 1
  ) {
    throw bad("invalid economy config values");
  }
  return ctx.tx(() => {
    const before = loadConfig(ctx.db);
    checkIfMatch(
      ctx.request,
      before,
      "The economy config was changed after you loaded it, so nothing was saved. Reload it and make your changes again.",
    );
    const dearest = ctx.db.first<ShopPrice>("SELECT subcategory, sell_price FROM shop_listings ORDER BY sell_price DESC LIMIT 1");
    if (dearest && config.sellCoinsPerHour < dearest.sell_price) {
      throw bad(
        `The hourly coin limit cannot be below ${dearest.sell_price}, what the shop pays for ${dearest.subcategory}, or it could not be sold.`,
      );
    }
    ctx.db.run(
      `UPDATE economy_config SET starting_slots = ?, slots_per_band = ?, band_base_cost = ?,
       band_growth_percent = ?, max_slots = ?, sell_items_per_minute = ?, sell_items_per_hour = ?,
       sell_coins_per_hour = ?, updated_at = CURRENT_TIMESTAMP WHERE id = 1`,
      config.startingSlots,
      config.slotsPerBand,
      config.bandBaseCost,
      config.bandGrowthPercent,
      config.maxSlots,
      config.sellItemsPerMinute,
      config.sellItemsPerHour,
      config.sellCoinsPerHour,
    );
    const after = loadConfig(ctx.db);
    logAdmin(ctx, "Saved the economy config", changedFields(before, after) || "no changes");
    return tagged(after);
  });
}

// Item catalog

const clashes = (name: string, listed: ItemName) =>
  bad(
    `${JSON.stringify(name)}: that name is in the shared list as ` +
      `${[listed.category, listed.subcategory, listed.material].filter(Boolean).join(" / ")}. Use the same category and spelling.`,
  );

function loadCatalog(db: Db, gameId: string) {
  return db
    .all<Mapping>("SELECT * FROM game_item_mappings WHERE game_id = ? ORDER BY native_item_id", gameId)
    .map((row) => ({
      nativeItemId: row.native_item_id,
      category: row.category,
      subcategory: row.subcategory,
      baseTier: row.base_tier,
      material: row.material || undefined,
      element: row.element || undefined,
      maxDurability: row.max_durability ?? undefined,
    }));
}

async function putCatalog(ctx: Ctx): Promise<Response> {
  const gameId = ctx.params.gameId!;
  const rows = await readRows(ctx.request, (row) => ({
    nativeItemId: field(row, "nativeItemId", isString) ?? "",
    category: field(row, "category", isString) ?? "",
    subcategory: field(row, "subcategory", isString) ?? "",
    baseTier: field(row, "baseTier", isInteger) ?? 0,
    material: field(row, "material", isString) ?? "",
    element: field(row, "element", isString) ?? "",
    maxDurability: field(row, "maxDurability", isInteger) ?? null,
  }));

  // The repeats would otherwise break the table's unique indexes and be a 500.
  const ids = new Set<string>();
  const names = new Set<string>();
  for (const row of rows) {
    if (blank(row.nativeItemId) || blank(row.category) || blank(row.subcategory)) {
      throw bad("nativeItemId, category and subcategory are required for every mapping");
    }
    if (ids.has(row.nativeItemId)) throw bad(`nativeItemId ${JSON.stringify(row.nativeItemId)} appears more than once`);
    ids.add(row.nativeItemId);
    const name = JSON.stringify([row.category, row.subcategory, row.material]);
    if (names.has(name)) {
      throw bad(`${JSON.stringify(row.nativeItemId)} has the same category, subcategory and material as another mapping`);
    }
    names.add(name);
    if (row.baseTier < 1 || row.baseTier > 10) throw bad("baseTier must be between 1 and 10 for every mapping");
  }

  return ctx.tx(() => {
    const before = loadCatalog(ctx.db, gameId);
    checkIfMatch(
      ctx.request,
      before,
      "The item catalog was changed after you loaded it, so nothing was saved. Reload it and make your changes again.",
    );
    ctx.db.run("DELETE FROM game_item_mappings WHERE game_id = ?", gameId);
    // Before the new rows, so that a name only this game used can be respelled.
    // The ones it keeps are added back as they were.
    pruneSharedList(ctx.db);
    const nameOf = (row: { category: string; subcategory: string; material?: string }) =>
      JSON.stringify([row.category, row.subcategory, row.material || ""]);
    const had = new Set(before.map(nameOf));
    const add = sharedList(ctx.db);
    for (const row of rows) {
      const listed = add(row, had.has(nameOf(row)));
      if (listed) throw clashes(row.nativeItemId, listed);
      ctx.db.run(
        `INSERT INTO game_item_mappings
         (id, game_id, native_item_id, category, subcategory, base_tier, material, element, max_durability)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`,
        crypto.randomUUID(),
        gameId,
        row.nativeItemId,
        row.category,
        row.subcategory,
        row.baseTier,
        row.material,
        row.element || null,
        row.maxDurability,
      );
    }
    const after = loadCatalog(ctx.db, gameId);
    logAdmin(ctx, `Saved the ${gameId} item catalog`, changedRows(before, after, (row) => row.nativeItemId));
    return empty(200, { ETag: etagOf(after) });
  });
}

// Shop prices

interface ShopRow {
  game_id: string;
  category: string;
  subcategory: string;
  sell_price: number;
  buy_price: number;
}

function loadShop(db: Db, gameId: string) {
  return db.all<ShopRow>("SELECT * FROM shop_listings WHERE game_id = ? ORDER BY subcategory", gameId).map((row) => ({
    category: row.category,
    subcategory: row.subcategory,
    sellPrice: row.sell_price,
    buyPrice: row.buy_price,
  }));
}

/**
 * Coins are shared between games, so whatever one game charges for a
 * subcategory has to be more than any game pays for it.
 */
function checkOtherGames(db: Db, gameId: string, rows: ReturnType<typeof loadShop>): void {
  const others = new Map<string, ShopRow[]>();
  for (const other of db.all<ShopRow>("SELECT * FROM shop_listings WHERE game_id != ? ORDER BY subcategory, game_id", gameId)) {
    others.set(other.subcategory, [...(others.get(other.subcategory) ?? []), other]);
  }
  for (const row of rows) {
    const name = JSON.stringify(row.subcategory);
    for (const other of others.get(row.subcategory) ?? []) {
      if (row.buyPrice <= other.sell_price) {
        throw bad(`subcategory ${name}: buyPrice must exceed ${other.sell_price}, which ${other.game_id} pays for it`);
      }
      if (row.sellPrice >= other.buy_price) {
        throw bad(`subcategory ${name}: sellPrice must be below ${other.buy_price}, which ${other.game_id} charges for it`);
      }
    }
  }
}

async function putShop(ctx: Ctx): Promise<Response> {
  const gameId = ctx.params.gameId!;
  const rows = await readRows(ctx.request, (row) => ({
    category: field(row, "category", isString) ?? "",
    subcategory: field(row, "subcategory", isString) ?? "",
    sellPrice: field(row, "sellPrice", isInteger) ?? 0,
    buyPrice: field(row, "buyPrice", isInteger) ?? 0,
  }));

  const seen = new Set<string>();
  for (const row of rows) {
    if (blank(row.category) || blank(row.subcategory)) throw bad("category and subcategory are required for every listing");
    if (seen.has(row.subcategory)) throw bad(`subcategory ${JSON.stringify(row.subcategory)} appears more than once`);
    seen.add(row.subcategory);
    if (row.sellPrice < 0 || row.buyPrice < 0) throw bad("sellPrice and buyPrice must be non-negative for every listing");
    if (row.buyPrice <= row.sellPrice) throw bad("buyPrice must exceed sellPrice for every listing");
  }

  return ctx.tx(() => {
    const before = loadShop(ctx.db, gameId);
    checkIfMatch(
      ctx.request,
      before,
      "The shop listings were changed after you loaded them, so nothing was saved. Reload them and make your changes again.",
    );
    checkOtherGames(ctx.db, gameId, rows);
    const { sellCoinsPerHour } = loadConfig(ctx.db);
    const over = rows.find((row) => row.sellPrice > sellCoinsPerHour);
    if (over) {
      throw bad(
        `${JSON.stringify(over.subcategory)} could not be sold, because one pays more than the hourly coin limit of ` +
          `${sellCoinsPerHour}. Raise the limit in the economy config first.`,
      );
    }
    ctx.db.run("DELETE FROM shop_listings WHERE game_id = ?", gameId);
    pruneSharedList(ctx.db);
    // A price covers every material of its subcategory, so it adds a name of
    // its own only when the list has none under that subcategory.
    const kindOf = (row: { category: string; subcategory: string }) => JSON.stringify([row.category, row.subcategory]);
    const had = new Set(before.map(kindOf));
    const known = new Set(ctx.db.all<ItemName>("SELECT category, subcategory FROM item_types").map(kindOf));
    const add = sharedList(ctx.db);
    for (const row of rows) {
      if (!known.has(kindOf(row))) {
        const listed = add({ ...row, material: "" }, had.has(kindOf(row)));
        if (listed) throw clashes(row.subcategory, listed);
      }
      ctx.db.run(
        "INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price) VALUES (?, ?, ?, ?, ?, ?)",
        crypto.randomUUID(),
        gameId,
        row.category,
        row.subcategory,
        row.sellPrice,
        row.buyPrice,
      );
    }
    const after = loadShop(ctx.db, gameId);
    logAdmin(ctx, `Saved the ${gameId} shop listings`, changedRows(before, after, (row) => row.subcategory));
    return empty(200, { ETag: etagOf(after) });
  });
}

/** Crafts and trades in the game that turn shop goods into more coins than they cost. */
function loops(ctx: Ctx): Response {
  const gameId = ctx.params.gameId!;
  const prices = new Map(
    ctx.db
      .all<{ native_item_id: string; sell: number; buy: number }>(
        `SELECT m.native_item_id, l.sell_price AS sell, l.buy_price AS buy
         FROM game_item_mappings m JOIN shop_listings l
           ON l.game_id = m.game_id AND l.category = m.category AND l.subcategory = m.subcategory
         WHERE m.game_id = ? AND m.material = ''`,
        gameId,
      )
      .map((row): [string, Price] => [row.native_item_id.replace(/^minecraft:/, ""), row]),
  );
  return json({ loops: coinLoops(gameId, (item) => prices.get(item)) });
}

// Locked items: ones the sweep set aside when it lost contact with their game.
// Only an administrator may settle them, because the player may still hold the
// item in the game.

function listLocked(ctx: Ctx): Response {
  const rows = ctx.db.all<ItemRow & { owner_username: string }>(
    `SELECT ci.*, p.username AS owner_username FROM canonical_items ci JOIN players p ON p.id = ci.owner_id
     WHERE ci.vault_state = 'Locked' ORDER BY ci.created_at, ci.id`,
  );
  return json(
    rows.map((row) => ({
      id: row.id,
      ownerId: row.owner_id,
      ownerUsername: row.owner_username,
      category: row.category,
      subcategory: row.subcategory,
      material: row.material || undefined,
      quantity: row.quantity,
      originGame: row.origin_game,
      sessionId: row.checked_out_to_session_id || undefined,
    })),
  );
}

async function resolveLocked(ctx: Ctx): Promise<Response> {
  const id = ctx.params.id!;
  const action = field(await readObject(ctx.request), "action", isString);
  if (action !== "return" && action !== "discard") throw bad('action must be "return" or "discard"');
  ctx.tx(() => {
    const item = ctx.db.first<ItemRow>("SELECT * FROM canonical_items WHERE id = ?", id);
    if (!item) throw new HttpError(404, "item not found");
    if (item.vault_state !== "Locked") throw new HttpError(409, "item is no longer locked");
    // Returning an item of which nothing is left would fill a slot with an empty row.
    const state = action === "return" && item.quantity > 0 ? "Stored" : "Consumed";
    ctx.db.run(
      "UPDATE canonical_items SET vault_state = ?, checked_out_to_game_id = NULL, checked_out_to_session_id = NULL WHERE id = ?",
      state,
      id,
    );
    logAdmin(
      ctx,
      action === "return" ? "Returned a locked item" : "Discarded a locked item",
      `${item.quantity} x ${[item.material, item.subcategory].filter(Boolean).join(" ")}, item ${id}, player ${item.owner_id}`,
    );
  });
  console.log(`admin resolved locked item ${id}: ${action}`);
  return empty();
}

// Game servers

const maxNameLength = 64;
const maxGameIdBytes = 64;
// What prints, by Go's unicode.IsPrint: no control, format or odd space characters.
const printable = /^[\p{L}\p{M}\p{N}\p{P}\p{S} ]+$/u;

interface ServerRow {
  id: string;
  name: string;
  game_id: string;
  created_at: string;
  last_used_at: string | null;
  revoked_at: string | null;
}

/** Revoked servers too, because items keep naming the server that vouched for them. */
function listServers(ctx: Ctx): Response {
  const time = (stored: string | null) => (stored === null ? undefined : rfc3339(stored));
  return json(
    ctx.db.all<ServerRow>("SELECT * FROM game_servers ORDER BY created_at, id").map((row) => ({
      id: row.id,
      name: row.name,
      gameId: row.game_id,
      createdAt: rfc3339(row.created_at),
      lastUsedAt: time(row.last_used_at),
      revokedAt: time(row.revoked_at),
    })),
  );
}

/** The only time a secret is ever sent: the vault keeps just its hash. */
const secretAnswer = (id: string, secret: string) => json({ id, secret }, 200, { "Cache-Control": "no-store" });

async function createServer(ctx: Ctx): Promise<Response> {
  const body = await readObject(ctx.request);
  const name = (field(body, "name", isString) ?? "").trim();
  const gameId = (field(body, "gameId", isString) ?? "").trim();
  if (!printable.test(name) || [...name].length > maxNameLength) {
    throw bad("a server needs a name of at most 64 printable characters");
  }
  if (gameId === "" || new TextEncoder().encode(gameId).length > maxGameIdBytes) {
    throw bad("a server needs a game id of at most 64 characters");
  }
  const id = crypto.randomUUID();
  const { raw, hash } = newToken();
  ctx.tx(() => {
    ctx.db.run("INSERT INTO game_servers (id, name, game_id, secret_hash) VALUES (?, ?, ?, ?)", id, name, gameId, hash);
    logAdmin(ctx, "Added a game server", `${name} (${gameId}), ${id}`);
  });
  console.log(`admin added game server ${id}`);
  return secretAnswer(id, raw);
}

const noServer = () => new HttpError(404, "server not found or revoked");

function serverName(db: Db, id: string): string {
  const server = db.first<{ name: string; game_id: string }>("SELECT name, game_id FROM game_servers WHERE id = ?", id);
  return server ? `${server.name} (${server.game_id}), ${id}` : id;
}

/** The old secret stops working at once. Players need not approve the server again. */
function rotateServer(ctx: Ctx): Response {
  const id = ctx.params.id!;
  const { raw, hash } = newToken();
  ctx.tx(() => {
    if (ctx.db.change("UPDATE game_servers SET secret_hash = ? WHERE id = ? AND revoked_at IS NULL", hash, id) === 0) throw noServer();
    logAdmin(ctx, "Changed a game server's secret", serverName(ctx.db, id));
  });
  console.log(`admin changed the secret of game server ${id}`);
  return secretAnswer(id, raw);
}

/** Ends a server and every approval of it, for good. */
function revokeServer(ctx: Ctx): Response {
  const id = ctx.params.id!;
  ctx.tx(() => {
    const changed = ctx.db.change("UPDATE game_servers SET revoked_at = CURRENT_TIMESTAMP WHERE id = ? AND revoked_at IS NULL", id);
    if (changed === 0) throw noServer();
    ctx.db.run("UPDATE server_grants SET revoked_at = CURRENT_TIMESTAMP WHERE server_id = ? AND revoked_at IS NULL", id);
    logAdmin(ctx, "Revoked a game server", serverName(ctx.db, id));
  });
  console.log(`admin revoked game server ${id}`);
  return empty();
}

function setMod(ctx: Ctx, blocked: boolean): Response {
  const gameId = ctx.params.gameId!;
  // Mod ids ignore case, so the listed spelling is the one stored.
  const wanted = ctx.params.modId!.toLowerCase();
  const id = (Object.hasOwn(refusedMods, gameId) ? refusedMods[gameId]! : []).find((mod) => mod.id.toLowerCase() === wanted)?.id;
  if (!id) throw new HttpError(404, "that mod is not on the list");
  ctx.tx(() => {
    const changed = ctx.db.change(
      blocked
        ? "DELETE FROM unblocked_mods WHERE game_id = ? AND mod_id = ?"
        : "INSERT INTO unblocked_mods (game_id, mod_id) VALUES (?, ?) ON CONFLICT (game_id, mod_id) DO NOTHING",
      gameId,
      id,
    );
    if (changed > 0) logAdmin(ctx, blocked ? "Blocked a mod" : "Unblocked a mod", `${id} (${gameId})`);
  });
  console.log(`admin ${blocked ? "blocked" : "unblocked"} ${gameId} mod ${id}`);
  return empty();
}

// The log itself

const logLength = 200;

/** The latest entries, newest first. */
function listLog(ctx: Ctx): Response {
  return json(
    ctx.db
      .all<{
        id: number;
        at: string;
        admin_player_id: string | null;
        admin_discord_id: string | null;
        username: string | null;
        action: string;
        detail: string;
      }>(
        `SELECT l.id, l.at, l.admin_player_id, l.admin_discord_id, p.username, l.action, l.detail
         FROM admin_log l LEFT JOIN players p ON p.id = l.admin_player_id
         ORDER BY l.id DESC LIMIT ?`,
        logLength,
      )
      .map((row) => ({
        id: row.id,
        at: rfc3339(row.at),
        adminAccountId: row.admin_player_id,
        adminDiscordId: row.admin_discord_id,
        adminUsername: row.username,
        action: row.action,
        detail: row.detail,
      })),
  );
}

export const routes: Route[] = [
  { ...admin, method: "GET", path: "/admin/log", handler: listLog },
  { ...admin, method: "GET", path: "/admin/economy-config", handler: (ctx) => tagged(loadConfig(ctx.db)) },
  { ...admin, method: "PUT", path: "/admin/economy-config", handler: putConfig },
  { ...admin, method: "GET", path: "/admin/game-item-mappings/:gameId", handler: (ctx) => tagged(loadCatalog(ctx.db, ctx.params.gameId!)) },
  { ...admin, method: "PUT", path: "/admin/game-item-mappings/:gameId", handler: putCatalog },
  { ...admin, method: "GET", path: "/admin/shop/:gameId", handler: (ctx) => tagged(loadShop(ctx.db, ctx.params.gameId!)) },
  { ...admin, method: "PUT", path: "/admin/shop/:gameId", handler: putShop },
  { ...admin, method: "GET", path: "/admin/shop/:gameId/loops", handler: loops },
  { ...admin, method: "GET", path: "/admin/locked-items", handler: listLocked },
  { ...admin, method: "POST", path: "/admin/locked-items/:id/resolve", handler: resolveLocked },
  { ...admin, method: "GET", path: "/admin/servers", handler: listServers },
  { ...admin, method: "POST", path: "/admin/servers", handler: createServer },
  { ...admin, method: "POST", path: "/admin/servers/:id/rotate", handler: rotateServer },
  { ...admin, method: "POST", path: "/admin/servers/:id/revoke", handler: revokeServer },
  { ...admin, method: "GET", path: "/admin/mods/:gameId", handler: (ctx) => json(modSettings(ctx.db, ctx.params.gameId!)) },
  { ...admin, method: "POST", path: "/admin/mods/:gameId/:modId/unblock", handler: (ctx) => setMod(ctx, false) },
  { ...admin, method: "POST", path: "/admin/mods/:gameId/:modId/block", handler: (ctx) => setMod(ctx, true) },
];
