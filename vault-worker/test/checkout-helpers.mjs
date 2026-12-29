import { api, itemRow, makeItem, makePlayer, one, sql } from "./harness.mjs";

export const sessionRow = (id) => one("SELECT * FROM checkout_sessions WHERE id = ?", id);
export const states = (...ids) => Promise.all(ids.map(async (id) => (await itemRow(id)).vault_state));
export const durabilityOf = async (id) => JSON.parse((await itemRow(id)).stats_json).durability;

export const checkout = (player, itemIds, gameId = "minecraft") =>
  api("POST", "/api/sessions", { token: player.token, body: { gameId, itemIds } });

/** A player with items already checked out. */
export async function session(count = 1, itemOverrides = {}) {
  const player = await makePlayer();
  const items = [];
  for (let i = 0; i < count; i++) items.push(await makeItem(player, itemOverrides));
  const created = await checkout(player, items);
  if (created.status !== 200) throw new Error(`checkout: ${created.status} ${JSON.stringify(created.body)}`);
  return { player, items, id: created.body.id };
}

export const post = (s, action, body, extra = {}) =>
  api("POST", `/api/sessions/${s.id}/${action}`, { token: s.player.token, body, ...extra });

/** What the sweeper leaves behind for a session that heartbeated and went quiet. */
export const abandon = (s) =>
  sql(
    ["UPDATE checkout_sessions SET status = 'Abandoned' WHERE id = ?", s.id],
    ["UPDATE canonical_items SET vault_state = 'Locked' WHERE checked_out_to_session_id = ?", s.id],
  );

/** Moves one of a session's times into the past. */
export const age = (s, column, minutes) =>
  sql([`UPDATE checkout_sessions SET ${column} = datetime('now', ?) WHERE id = ?`, `-${minutes} minutes`, s.id]);
