// Port of vault/internal/api/sessions.go. Every function here is synchronous and
// the callers that write run it inside one transactionSync. A thrown HttpError
// rolls that transaction back; returning a response would commit it.
import { allowGame, type Caller } from "./auth";
import type { Db } from "./db";
import { HttpError, field, isBoolean, isInteger, isNumber, isString, list } from "./http";
import { parseStats, toItem, type ItemRow, type RuleRow, type SessionRow } from "./model";

export interface LiveState {
  itemId: string;
  durability?: number;
  quantity?: number;
  unconfirmed: boolean;
}

export interface Report {
  items: LiveState[];
  claimId: string;
}

export function decodeReport(body: Record<string, unknown>): Report {
  const items = list(body, "items").map((entry) => {
    if (typeof entry !== "object" || Array.isArray(entry)) throw new HttpError(400, "invalid request body");
    const state = (entry ?? {}) as Record<string, unknown>;
    return {
      itemId: field(state, "itemId", isString) ?? "",
      durability: field(state, "durability", isNumber),
      quantity: field(state, "quantity", isInteger),
      unconfirmed: field(state, "unconfirmed", isBoolean) ?? false,
    };
  });
  return { items, claimId: field(body, "claimId", isString) ?? "" };
}

const claimedMessage = "session was claimed by another game client";
const goneMessage = "one or more items are no longer checked out";
const notEligible = () => new HttpError(400, "one or more items are not eligible");
const noSession = () => new HttpError(404, "session not found");
const notActive = () => new HttpError(404, "session not found or not active");
const abandoned = (id: string) =>
  new HttpError(409, "abandoned", { error: "session was abandoned and can no longer be reconciled", id });

const itemById = (db: Db, id: string) => db.first<ItemRow>("SELECT * FROM canonical_items WHERE id = ?", id);
const sessionById = (db: Db, id: string) => db.first<SessionRow>("SELECT * FROM checkout_sessions WHERE id = ?", id);
const activeSession = (db: Db, playerId: string, gameId: string) =>
  db.first<SessionRow>(
    "SELECT * FROM checkout_sessions WHERE player_id = ? AND game_id = ? AND status = 'Active' ORDER BY started_at DESC LIMIT 1",
    playerId,
    gameId,
  );
const rulesFor = (db: Db, gameId: string) => db.all<RuleRow>("SELECT * FROM import_rules WHERE game_id = ?", gameId);
const itemIdsOf = (session: SessionRow) => (JSON.parse(session.item_ids_json) as string[] | null) ?? [];

function subcategoryAccepted(rule: RuleRow, subcategory: string): boolean {
  const listed = (source: string): boolean | undefined => {
    try {
      const names = JSON.parse(source) as unknown;
      if (names === null) return false;
      if (!Array.isArray(names) || !names.every(isString)) throw new Error("not a list of strings");
      return names.includes(subcategory);
    } catch (error) {
      console.log(`import rule ${rule.id}: unreadable subcategory list: ${error}`);
      return undefined;
    }
  };
  if (rule.subcategory_allowlist_json !== null && listed(rule.subcategory_allowlist_json) !== true) return false;
  if (rule.subcategory_denylist_json !== null && listed(rule.subcategory_denylist_json) !== false) return false;
  return true;
}

function evaluate(row: ItemRow, gameId: string, rules: RuleRow[]) {
  const refused = (reason: string) => ({ itemId: row.id, eligible: false, reason });
  if (row.origin_game !== gameId) return refused("from another game");
  const rule = rules.find((r) => r.category === row.category);
  if (!rule || rule.allowed === 0) return refused("category not accepted");
  if (!subcategoryAccepted(rule, row.subcategory)) return refused("subcategory not accepted");
  if (rule.max_tier !== null && row.tier > rule.max_tier) return refused("tier too high");
  return { itemId: row.id, eligible: true };
}

export function eligibility(db: Db, caller: Caller, gameId: string) {
  allowGame(caller, gameId);
  const rows = db.all<ItemRow>(
    "SELECT * FROM canonical_items WHERE owner_id = ? AND vault_state = 'Stored' ORDER BY created_at",
    caller.playerId,
  );
  const rules = rulesFor(db, gameId);
  return rows.map((row) => evaluate(row, gameId, rules));
}

export function decodeCreate(body: Record<string, unknown>) {
  const gameId = field(body, "gameId", isString) ?? "";
  const itemIds = list(body, "itemIds").map((id) => {
    if (id !== null && !isString(id)) throw new HttpError(400, "invalid request body");
    return id ?? "";
  });
  if (!gameId || itemIds.length === 0) throw new HttpError(400, "invalid request body");
  return { gameId, itemIds };
}

export function create(db: Db, caller: Caller, gameId: string, itemIds: string[]) {
  const rules = rulesFor(db, gameId);
  for (const itemId of itemIds) {
    const row = itemById(db, itemId);
    if (!row || row.owner_id !== caller.playerId || row.vault_state !== "Stored") throw notEligible();
    if (!evaluate(row, gameId, rules).eligible) throw notEligible();
  }
  const existing = activeSession(db, caller.playerId, gameId);
  if (existing) {
    throw new HttpError(409, "conflict", { error: "active session already exists", id: existing.id });
  }
  const session = db.first<SessionRow>(
    "INSERT INTO checkout_sessions (id, player_id, game_id, item_ids_json) VALUES (?, ?, ?, ?) RETURNING *",
    crypto.randomUUID(),
    caller.playerId,
    gameId,
    JSON.stringify(itemIds),
  )!;
  for (const itemId of itemIds) {
    const checkedOut = db.first(
      `UPDATE canonical_items SET vault_state = 'CheckedOut', checked_out_to_game_id = ?, checked_out_to_session_id = ?
       WHERE id = ? AND vault_state = 'Stored' RETURNING id`,
      gameId,
      session.id,
      itemId,
    );
    if (!checkedOut) throw new HttpError(500, "failed to check out item");
  }
  return { id: session.id, gameId: session.game_id, status: session.status };
}

export function get(db: Db, caller: Caller, sessionId: string) {
  const session = sessionById(db, sessionId);
  if (!session) throw noSession();
  if (session.player_id !== caller.playerId) throw new HttpError(403, "forbidden");
  allowGame(caller, session.game_id);
  const items = [];
  for (const itemId of itemIdsOf(session)) {
    const row = itemById(db, itemId);
    if (!row) {
      if (session.status !== "Active") continue;
      throw new HttpError(500, "failed to load session items");
    }
    const item = toItem(row);
    const mapping = db.first<{ native_item_id: string }>(
      `SELECT native_item_id FROM game_item_mappings
       WHERE game_id = ? AND category = ? AND subcategory = ? AND COALESCE(material, '') = COALESCE(?, '')`,
      session.game_id,
      item.category,
      item.subcategory,
      item.material ?? null,
    );
    if (!mapping) {
      console.log(`session ${session.id}: no catalog mapping for item ${item.id}, omitting from response`);
      continue;
    }
    items.push({ item, nativeItemId: mapping.native_item_id, durabilityFraction: item.stats.durability });
  }
  return { id: session.id, gameId: session.game_id, status: session.status, items };
}

export function active(db: Db, caller: Caller, gameId: string) {
  allowGame(caller, gameId);
  const session = activeSession(db, caller.playerId, gameId);
  if (!session) throw new HttpError(404, "no active session");
  return { id: session.id, gameId: session.game_id, status: session.status };
}

export function myItems(db: Db, caller: Caller) {
  return db
    .all<ItemRow>(
      "SELECT * FROM canonical_items WHERE owner_id = ? AND vault_state != 'Consumed' ORDER BY created_at",
      caller.playerId,
    )
    .map(toItem);
}

function ownedActiveSession(db: Db, caller: Caller, sessionId: string): SessionRow {
  const session = sessionById(db, sessionId);
  if (!session || session.player_id !== caller.playerId || session.status !== "Active") throw notActive();
  return session;
}

export function claim(db: Db, caller: Caller, sessionId: string, claimId: string) {
  const session = db.first<SessionRow>(
    `UPDATE checkout_sessions SET claim_id = ?1, last_heartbeat_at = CURRENT_TIMESTAMP
     WHERE id = ?2 AND player_id = ?3 AND status = 'Active' AND (claim_id IS NULL OR claim_id = ?1) RETURNING *`,
    claimId,
    sessionId,
    caller.playerId,
  );
  if (!session) {
    allowGame(caller, ownedActiveSession(db, caller, sessionId).game_id);
    throw new HttpError(409, claimedMessage);
  }
  allowGame(caller, session.game_id);
  return { claimed: true };
}

function validateStates(session: SessionRow, states: LiveState[]): void {
  const checkedOut = new Set(itemIdsOf(session));
  const seen = new Set<string>();
  for (const state of states) {
    if (!checkedOut.has(state.itemId)) throw new HttpError(400, "one or more items are not part of this session");
    if (seen.has(state.itemId)) throw new HttpError(400, "duplicate item ids in request");
    seen.add(state.itemId);
  }
}

function applyLiveState(db: Db, states: LiveState[]): void {
  for (const state of states) {
    const row = itemById(db, state.itemId);
    if (!row) throw new HttpError(409, goneMessage);
    const stats = parseStats(row);
    if (state.durability !== undefined) {
      let durability = Math.min(1, Math.max(0, state.durability));
      if (stats.durability !== undefined) durability = Math.min(durability, stats.durability);
      stats.durability = durability;
    }
    let quantity = row.quantity;
    if (state.quantity !== undefined) quantity = Math.min(row.quantity, Math.max(0, state.quantity));
    const updated = db.first(
      "UPDATE canonical_items SET stats_json = ?, quantity = ? WHERE id = ? AND vault_state = 'CheckedOut' RETURNING id",
      JSON.stringify({ power: stats.power, durability: stats.durability, defense: stats.defense }),
      quantity,
      state.itemId,
    );
    if (!updated) throw new HttpError(409, goneMessage);
  }
}

export function heartbeat(db: Db, caller: Caller, sessionId: string, report: Report): void {
  const session = ownedActiveSession(db, caller, sessionId);
  allowGame(caller, session.game_id);
  validateStates(session, report.items);
  let states = report.items;
  if (session.claim_id !== null && session.claim_id !== report.claimId) {
    if (report.claimId !== "") throw new HttpError(409, claimedMessage);
    states = [];
  }
  applyLiveState(db, states);
  db.run("UPDATE checkout_sessions SET last_heartbeat_at = CURRENT_TIMESTAMP WHERE id = ?", session.id);
}

function returnedState(db: Db, itemId: string): "Stored" | "Consumed" {
  const row = itemById(db, itemId);
  if (!row) throw new HttpError(409, goneMessage);
  return row.quantity <= 0 ? "Consumed" : "Stored";
}

function returnItem(db: Db, itemId: string, vaultState: string): void {
  const updated = db.first(
    `UPDATE canonical_items SET vault_state = ?, checked_out_to_game_id = NULL, checked_out_to_session_id = NULL
     WHERE id = ? AND vault_state = 'CheckedOut' RETURNING id`,
    vaultState,
    itemId,
  );
  if (!updated) throw new HttpError(409, goneMessage);
}

export function reconcile(db: Db, caller: Caller, sessionId: string, report: Report): void {
  const session = sessionById(db, sessionId);
  if (!session || session.player_id !== caller.playerId) throw noSession();
  allowGame(caller, session.game_id);
  let late = false;
  if (session.status === "Reconciled") return;
  if (session.status === "Abandoned") {
    if (session.claim_id === null || session.claim_id !== report.claimId) throw abandoned(session.id);
    late = true;
  } else if (session.status !== "Active") {
    throw noSession();
  }
  if (session.claim_id !== null && session.claim_id !== report.claimId) throw new HttpError(409, claimedMessage);
  validateStates(session, report.items);
  let itemIds = itemIdsOf(session);
  let states = report.items;
  if (late) {
    itemIds = itemIds.filter((id) =>
      db.first(
        `UPDATE canonical_items SET vault_state = 'CheckedOut'
         WHERE id = ? AND vault_state = 'Locked' AND checked_out_to_session_id = ? RETURNING id`,
        id,
        session.id,
      ),
    );
    if (itemIds.length === 0) throw abandoned(session.id);
    const reopened = new Set(itemIds);
    states = states.filter((s) => reopened.has(s.itemId));
  }
  applyLiveState(db, states.filter((s) => !s.unconfirmed));
  const reported = new Set<string>();
  for (const state of states) {
    const vaultState = returnedState(db, state.itemId);
    returnItem(db, state.itemId, state.unconfirmed ? "Locked" : vaultState);
    reported.add(state.itemId);
  }
  for (const itemId of itemIds) {
    if (!reported.has(itemId)) returnItem(db, itemId, returnedState(db, itemId));
  }
  const closed = late
    ? db.first(
        `UPDATE checkout_sessions SET status = 'Reconciled', ended_at = CURRENT_TIMESTAMP
         WHERE id = ? AND status = 'Abandoned' AND claim_id = ? RETURNING id`,
        session.id,
        session.claim_id,
      )
    : db.first(
        `UPDATE checkout_sessions SET status = 'Reconciled', ended_at = CURRENT_TIMESTAMP
         WHERE id = ? AND status = 'Active' RETURNING id`,
        session.id,
      );
  if (!closed) throw new HttpError(409, goneMessage);
  if (late) console.log(`session ${session.id}: late final report settled ${itemIds.length} locked item(s)`);
}
