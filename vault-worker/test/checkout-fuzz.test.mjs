// Random, overlapping and partly hostile traffic; nothing may duplicate or vanish.
import assert from "node:assert/strict";
import { test } from "node:test";
import * as c from "./checkout-helpers.mjs";
import * as harness from "./harness.mjs";

const h = { ...harness, ...c };

const rounds = Number(process.env.FUZZ_ROUNDS ?? 60);
let seed = Number(process.env.FUZZ_SEED ?? 1);
const random = () => (seed = (seed * 48271) % 2147483647) / 2147483647;
const pick = (list) => list[Math.floor(random() * list.length)];

/** No item is ever spendable twice or lost, for the given players. */
async function checkInvariants(players, initialQuantities) {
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

test("random overlapping traffic keeps every item accounted for", { timeout: 600_000 }, async () => {
  const players = [];
  const initial = new Map();
  for (let p = 0; p < 4; p++) {
    const player = await h.makePlayer();
    player.items = [];
    player.sessions = [];
    for (let i = 0; i < 5; i++) {
      const id = await h.makeItem(player, { quantity: 20 });
      player.items.push(id);
      initial.set(id, 20);
    }
    players.push(player);
  }
  const tally = {};
  const act = async () => {
    const player = pick(players);
    const kind = pick(["checkout", "checkout", "claim", "heartbeat", "heartbeat", "reconcile", "abandon"]);
    let res;
    if (kind === "checkout" || player.sessions.length === 0) {
      res = await h.checkout(player, player.items.filter(() => random() < 0.4));
      if (res.status === 200) player.sessions.push(res.body.id);
    } else {
      // Mostly the newest session, sometimes a stale one.
      const id = random() < 0.8 ? player.sessions.at(-1) : pick(player.sessions);
      const s = { id, player };
      if (kind === "abandon") {
        await h.abandon(s);
        res = { status: 200 };
      } else if (kind === "claim") {
        res = await h.post(s, "claim", { claimId: pick(["a", "b"]) });
      } else {
        const items = player.items
          .filter(() => random() < 0.3)
          .map((itemId) => ({ itemId, quantity: Math.floor(random() * 25) - 2, unconfirmed: random() < 0.05 }));
        res = await h.post(s, kind, { claimId: pick(["", "a", "b"]), items: random() < 0.6 ? items.slice(0, 1) : items });
      }
    }
    assert.ok(res.status < 500, `${kind} answered ${res.status} ${JSON.stringify(res.body)}`);
    tally[`${kind} ${res.status}`] = (tally[`${kind} ${res.status}`] ?? 0) + 1;
  };

  for (let round = 0; round < rounds; round++) {
    await Promise.all(Array.from({ length: 16 }, act));
    await checkInvariants(players, initial);
    // Settle locked items now and then, as an administrator would, so play goes on.
    if (round % 5 === 4) {
      await h.sql([
        `UPDATE canonical_items SET vault_state = 'Stored', checked_out_to_session_id = NULL
         WHERE vault_state = 'Locked' AND owner_id IN (?, ?, ?, ?)`,
        ...players.map((p) => p.id),
      ]);
    }
  }
  assert.ok(tally["checkout 200"] && tally["reconcile 200"], JSON.stringify(tally));
});
