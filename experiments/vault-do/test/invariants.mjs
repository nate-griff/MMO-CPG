import assert from "node:assert/strict";
import * as h from "./harness.mjs";

/** No item is ever spendable twice or lost, for the given players. */
export async function checkInvariants(players, initialQuantities) {
  const marks = players.map(() => "?").join();
  const ids = players.map((p) => p.id);
  const [items, sessions] = await h.sql(
    [`SELECT * FROM canonical_items WHERE owner_id IN (${marks})`, ...ids],
    [`SELECT * FROM checkout_sessions WHERE player_id IN (${marks})`, ...ids],
  );
  assert.equal(items.length, initialQuantities.size, "item rows appeared or vanished");
  const held = new Map();
  const perGame = new Set();
  for (const s of sessions.filter((s) => s.status === "Active")) {
    const key = `${s.player_id}/${s.game_id}`;
    assert.ok(!perGame.has(key), "two active sessions for one player and game");
    perGame.add(key);
    for (const id of JSON.parse(s.item_ids_json)) {
      assert.ok(!held.has(id), `item ${id} is in two active sessions`);
      held.set(id, s.id);
    }
  }
  for (const item of items) {
    assert.ok(item.quantity <= initialQuantities.get(item.id), `item ${item.id} grew`);
    if (held.has(item.id)) {
      assert.equal(item.vault_state, "CheckedOut", `item ${item.id} is in an active session but ${item.vault_state}`);
      assert.equal(item.checked_out_to_session_id, held.get(item.id));
    } else {
      assert.notEqual(item.vault_state, "CheckedOut", `item ${item.id} is checked out to nothing`);
    }
  }
}
