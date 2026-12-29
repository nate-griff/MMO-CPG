// Behaviour taken from the Go vault's sessions*_test.go, gamescope, serverauth
// and adaptertoken tests.
import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { describe, test } from "node:test";
import * as h from "./harness.mjs";

const eligibility = (player, game = "minecraft") =>
  h.api("POST", `/api/games/${game}/eligibility`, { token: player.token });
const claimed = "session was claimed by another game client";
const gone = "one or more items are no longer checked out";
const notEligible = "one or more items are not eligible";

describe("eligibility", () => {
  test("seeded Minecraft item is eligible, unknown category is not", async () => {
    const player = await h.makePlayer();
    const sword = await h.makeItem(player);
    const odd = await h.makeItem(player, { category: "Vehicle" });
    const { status, body } = await eligibility(player);
    assert.equal(status, 200);
    assert.deepEqual(body.find((r) => r.itemId === sword), { itemId: sword, eligible: true });
    assert.deepEqual(body.find((r) => r.itemId === odd), { itemId: odd, eligible: false, reason: "category not accepted" });
  });

  test("rule matrix", async () => {
    const game = `g-${randomUUID()}`;
    const player = await h.makePlayer(game);
    const rule = (category, allowed, maxTier, allow = null, deny = null) => [
      `INSERT INTO import_rules (id, game_id, category, allowed, max_tier, subcategory_allowlist_json,
       subcategory_denylist_json) VALUES (?, ?, ?, ?, ?, ?, ?)`,
      randomUUID(), game, category, allowed, maxTier, allow, deny,
    ];
    await h.sql(
      rule("Open", 1, null),
      rule("Shut", 0, null),
      rule("Capped", 1, 3),
      rule("Listed", 1, null, '["Yes"]'),
      rule("Denied", 1, null, null, '["No"]'),
      rule("Broken", 1, null, "not json"),
    );
    const cases = [
      ["Open", "Any", 9, true],
      ["Shut", "Any", 1, "category not accepted"],
      ["Missing", "Any", 1, "category not accepted"],
      ["Capped", "Any", 3, true],
      ["Capped", "Any", 4, "tier too high"],
      ["Listed", "Yes", 1, true],
      ["Listed", "No", 1, "subcategory not accepted"],
      ["Denied", "Yes", 1, true],
      ["Denied", "No", 1, "subcategory not accepted"],
      ["Broken", "Yes", 1, "subcategory not accepted"],
    ];
    const ids = [];
    for (const [category, subcategory, tier] of cases) {
      ids.push(await h.makeItem(player, { category, subcategory, tier, game }));
    }
    const foreign = await h.makeItem(player, { category: "Open", game: "minecraft" });
    const { body } = await eligibility(player, game);
    cases.forEach(([category, , , want], i) => {
      const got = body.find((r) => r.itemId === ids[i]);
      assert.equal(got.eligible ? true : got.reason, want, `${category} #${i}`);
    });
    assert.equal(body.find((r) => r.itemId === foreign).reason, "from another game");
  });
});

describe("checkout", () => {
  test("checks items out and returns them with native ids", async () => {
    const s = await h.session(2);
    assert.deepEqual(await h.states(...s.items), ["CheckedOut", "CheckedOut"]);
    assert.equal((await h.itemRow(s.items[0])).checked_out_to_session_id, s.id);
    const got = await h.api("GET", `/api/sessions/${s.id}`, { token: s.player.token });
    assert.equal(got.status, 200);
    assert.equal(got.body.status, "Active");
    assert.equal(got.body.items.length, 2);
    assert.equal(got.body.items[0].nativeItemId, "minecraft:iron_sword");
    assert.equal(got.body.items[0].durabilityFraction, 0.8);
    assert.equal(got.body.items[0].item.vaultState, "CheckedOut");
  });

  test("an unmapped item is left out of the session, the rest returned", async () => {
    const player = await h.makePlayer();
    const sword = await h.makeItem(player);
    const unmapped = await h.makeItem(player, { subcategory: "Spatula" });
    const created = await h.checkout(player, [sword, unmapped]);
    const got = await h.api("GET", `/api/sessions/${created.body.id}`, { token: player.token });
    assert.deepEqual(got.body.items.map((i) => i.item.id), [sword]);
  });

  test("a finished session leaves out an item sold since", async () => {
    const s = await h.session(2);
    await h.post(s, "reconcile", { items: [] });
    await h.sql(["DELETE FROM canonical_items WHERE id = ?", s.items[0]]);
    const got = await h.api("GET", `/api/sessions/${s.id}`, { token: s.player.token });
    assert.equal(got.status, 200);
    assert.deepEqual(got.body.items.map((i) => i.item.id), [s.items[1]]);
  });

  test("refuses another player's item, and changes nothing", async () => {
    const [a, b] = [await h.makePlayer(), await h.makePlayer()];
    const mine = await h.makeItem(a);
    const theirs = await h.makeItem(b);
    const refused = await h.checkout(a, [mine, theirs]);
    assert.deepEqual([refused.status, refused.body], [400, notEligible]);
    assert.deepEqual(await h.states(mine, theirs), ["Stored", "Stored"]);
  });

  test("refuses checked out, duplicate, ineligible and missing items", async () => {
    const s = await h.session(1);
    const again = await h.checkout(s.player, s.items);
    assert.deepEqual([again.status, again.body], [400, notEligible]);
    const player = await h.makePlayer();
    const item = await h.makeItem(player);
    const dup = await h.checkout(player, [item, item]);
    assert.deepEqual([dup.status, dup.body], [400, "duplicate item ids in request"]);
    const odd = await h.makeItem(player, { category: "Vehicle" });
    assert.equal((await h.checkout(player, [item, odd])).status, 400);
    assert.equal((await h.checkout(player, ["no-such-item"])).status, 400);
    assert.equal((await h.checkout(player, [])).status, 400);
    assert.equal((await h.api("POST", "/api/sessions", { token: player.token, raw: "{" })).status, 400);
    assert.equal((await h.api("POST", "/api/sessions", { token: player.token, body: { gameId: 3, itemIds: [item] } })).status, 400);
    assert.deepEqual(await h.states(item, odd), ["Stored", "Stored"]);
  });

  test("one active session per game; a new one after it closes", async () => {
    const s = await h.session(1);
    const second = await h.makeItem(s.player);
    const conflict = await h.checkout(s.player, [second]);
    assert.equal(conflict.status, 409);
    assert.deepEqual(conflict.body, { error: "active session already exists", id: s.id });
    assert.deepEqual(await h.states(second), ["Stored"]);
    const found = await h.api("GET", "/api/players/me/sessions/active?gameId=minecraft", { token: s.player.token });
    assert.equal(found.body.id, s.id);
    await h.post(s, "reconcile", { items: [] });
    const none = await h.api("GET", "/api/players/me/sessions/active?gameId=minecraft", { token: s.player.token });
    assert.deepEqual([none.status, none.body], [404, "no active session"]);
    assert.equal((await h.checkout(s.player, [second])).status, 200);
  });

  test("allowed after the earlier session was abandoned", async () => {
    const s = await h.session(1);
    await h.abandon(s);
    assert.equal((await h.checkout(s.player, [await h.makeItem(s.player)])).status, 200);
  });

  test("another player cannot read, heartbeat, claim or reconcile", async () => {
    const s = await h.session(1);
    const other = await h.makePlayer();
    const get = await h.api("GET", `/api/sessions/${s.id}`, { token: other.token });
    assert.deepEqual([get.status, get.body], [403, "forbidden"]);
    const missing = await h.api("GET", "/api/sessions/nope", { token: other.token });
    assert.deepEqual([missing.status, missing.body], [404, "session not found"]);
    const as = { token: other.token };
    assert.equal((await h.post(s, "heartbeat", { items: [] }, as)).status, 404);
    assert.equal((await h.post(s, "claim", { claimId: "c" }, as)).status, 404);
    assert.equal((await h.post(s, "reconcile", { items: [] }, as)).status, 404);
    assert.deepEqual(await h.states(...s.items), ["CheckedOut"]);
  });
});

describe("heartbeat", () => {
  test("applies wear and quantity one way only, on the reported items", async () => {
    const s = await h.session(2, { quantity: 10 });
    const [a, b] = s.items;
    assert.equal((await h.post(s, "heartbeat", { items: [{ itemId: a, durability: 0.5, quantity: 6 }] })).status, 200);
    assert.equal((await h.itemRow(a)).quantity, 6);
    assert.equal(JSON.parse((await h.itemRow(a)).stats_json).durability, 0.5);
    assert.equal((await h.itemRow(b)).quantity, 10);
    assert.ok((await h.sessionRow(s.id)).last_heartbeat_at);
    await h.post(s, "heartbeat", { items: [{ itemId: a, durability: 7, quantity: 99 }] });
    assert.equal((await h.itemRow(a)).quantity, 6);
    assert.equal(JSON.parse((await h.itemRow(a)).stats_json).durability, 0.5);
    await h.post(s, "heartbeat", { items: [{ itemId: a, durability: -1, quantity: -5 }] });
    assert.equal((await h.itemRow(a)).quantity, 0);
    assert.equal(JSON.parse((await h.itemRow(a)).stats_json).durability, 0);
  });

  test("rejects an item outside the session and a repeated one", async () => {
    const s = await h.session(1);
    const other = await h.session(1);
    const foreign = await h.post(s, "heartbeat", { items: [{ itemId: other.items[0], quantity: 0 }] });
    assert.deepEqual([foreign.status, foreign.body], [400, "one or more items are not part of this session"]);
    const dup = await h.post(s, "heartbeat", { items: [{ itemId: s.items[0] }, { itemId: s.items[0] }] });
    assert.equal(dup.status, 400);
    assert.equal((await h.itemRow(other.items[0])).quantity, 1);
  });

  test("rolls back everything when one item is no longer checked out", async () => {
    const s = await h.session(2, { quantity: 10 });
    await h.sql(["UPDATE canonical_items SET vault_state = 'Stored' WHERE id = ?", s.items[1]]);
    const res = await h.post(s, "heartbeat", { items: s.items.map((itemId) => ({ itemId, quantity: 1 })) });
    assert.deepEqual([res.status, res.body], [409, gone]);
    assert.equal((await h.itemRow(s.items[0])).quantity, 10);
    assert.equal((await h.sessionRow(s.id)).last_heartbeat_at, null);
  });
});

describe("reconcile", () => {
  test("returns every item, reported or not, and replays as 200", async () => {
    const s = await h.session(2, { quantity: 4 });
    const body = { items: [{ itemId: s.items[0], quantity: 2 }] };
    assert.equal((await h.post(s, "reconcile", body)).status, 200);
    assert.deepEqual(await h.states(...s.items), ["Stored", "Stored"]);
    assert.equal((await h.sessionRow(s.id)).status, "Reconciled");
    assert.equal((await h.post(s, "reconcile", { items: [{ itemId: s.items[0], quantity: 1 }] })).status, 200);
    assert.equal((await h.itemRow(s.items[0])).quantity, 2);
    assert.equal((await h.post(s, "heartbeat", { items: [] })).status, 404);
  });

  test("zero quantity is Consumed, including what a heartbeat used up", async () => {
    const s = await h.session(3, { quantity: 4 });
    const [now, earlier, untouched] = s.items;
    await h.post(s, "heartbeat", { items: [{ itemId: earlier, quantity: 0 }] });
    await h.post(s, "reconcile", { items: [{ itemId: now, quantity: 0 }] });
    assert.deepEqual(await h.states(now, earlier, untouched), ["Consumed", "Consumed", "Stored"]);
  });

  test("an unconfirmed item is Locked and never Consumed", async () => {
    const s = await h.session(2, { quantity: 4 });
    await h.post(s, "reconcile", { items: [{ itemId: s.items[0], quantity: 0, unconfirmed: true }] });
    assert.deepEqual(await h.states(...s.items), ["Locked", "Stored"]);
    assert.equal((await h.itemRow(s.items[0])).quantity, 4);
  });

  test("rejects foreign and repeated items, and missing sessions", async () => {
    const s = await h.session(1);
    const other = await h.session(1);
    assert.equal((await h.post(s, "reconcile", { items: [{ itemId: other.items[0] }] })).status, 400);
    assert.equal((await h.post(s, "reconcile", { items: [{ itemId: s.items[0] }, { itemId: s.items[0] }] })).status, 400);
    assert.equal((await h.api("POST", "/api/sessions/nope/reconcile", { token: s.player.token, body: {} })).status, 404);
    assert.deepEqual(await h.states(s.items[0], other.items[0]), ["CheckedOut", "CheckedOut"]);
  });

  test("rolls back everything when one item is no longer checked out", async () => {
    const s = await h.session(2, { quantity: 10 });
    await h.sql(["UPDATE canonical_items SET vault_state = 'Stored' WHERE id = ?", s.items[1]]);
    const res = await h.post(s, "reconcile", { items: [{ itemId: s.items[0], quantity: 3 }] });
    assert.deepEqual([res.status, res.body], [409, gone]);
    assert.deepEqual(await h.states(s.items[0]), ["CheckedOut"]);
    assert.equal((await h.itemRow(s.items[0])).quantity, 10);
    assert.equal((await h.sessionRow(s.id)).status, "Active");
  });

  test("an abandoned, unclaimed session answers 409 and keeps its items Locked", async () => {
    const s = await h.session(1);
    await h.abandon(s);
    const res = await h.post(s, "reconcile", { items: [] });
    assert.equal(res.status, 409);
    assert.deepEqual(res.body, { error: "session was abandoned and can no longer be reconciled", id: s.id });
    assert.deepEqual(await h.states(...s.items), ["Locked"]);
  });
});

describe("claims", () => {
  test("exclusive, repeatable, confirmed in JSON", async () => {
    const s = await h.session(1);
    const first = await h.post(s, "claim", { claimId: "one" });
    assert.deepEqual([first.status, first.body], [200, { claimed: true }]);
    assert.equal((await h.post(s, "claim", { claimId: "one" })).status, 200);
    const second = await h.post(s, "claim", { claimId: "two" });
    assert.deepEqual([second.status, second.body], [409, claimed]);
    assert.ok((await h.sessionRow(s.id)).last_heartbeat_at);
  });

  test("bad bodies and unknown sessions", async () => {
    const s = await h.session(1);
    for (const body of [{}, { claimId: "" }, { claimId: "x".repeat(65) }]) {
      assert.equal((await h.post(s, "claim", body)).status, 400);
    }
    assert.equal((await h.post(s, "claim", { claimId: "é".repeat(64) })).status, 200);
    assert.equal((await h.api("POST", "/api/sessions/nope/claim", { token: s.player.token, body: { claimId: "a" } })).status, 404);
  });

  test("only the claiming client changes items or reconciles", async () => {
    const s = await h.session(1, { quantity: 10 });
    const [itemId] = s.items;
    await h.post(s, "claim", { claimId: "mine" });
    const other = await h.post(s, "heartbeat", { claimId: "theirs", items: [{ itemId, quantity: 1 }] });
    assert.deepEqual([other.status, other.body], [409, claimed]);
    assert.equal((await h.post(s, "heartbeat", { items: [{ itemId, quantity: 1 }] })).status, 200);
    assert.equal((await h.itemRow(itemId)).quantity, 10);
    assert.equal((await h.post(s, "reconcile", { items: [] })).status, 409);
    assert.equal((await h.post(s, "reconcile", { claimId: "theirs" })).status, 409);
    assert.equal((await h.post(s, "reconcile", { claimId: "mine" })).status, 200);
    assert.deepEqual(await h.states(itemId), ["Stored"]);
  });

  test("an unclaimed session ignores claimId", async () => {
    const s = await h.session(1, { quantity: 10 });
    await h.post(s, "heartbeat", { claimId: "any", items: [{ itemId: s.items[0], quantity: 7 }] });
    assert.equal((await h.itemRow(s.items[0])).quantity, 7);
    assert.equal((await h.post(s, "reconcile", { claimId: "other" })).status, 200);
  });
});

describe("late reports", () => {
  async function lateSession(count, extra = {}) {
    const s = await h.session(count, extra);
    await h.post(s, "claim", { claimId: "mine" });
    await h.abandon(s);
    return s;
  }

  test("the claiming client's late report settles locked items, once", async () => {
    const s = await lateSession(2, { quantity: 5 });
    const res = await h.post(s, "reconcile", { claimId: "mine", items: [{ itemId: s.items[0], quantity: 2 }] });
    assert.equal(res.status, 200);
    assert.deepEqual(await h.states(...s.items), ["Stored", "Stored"]);
    assert.equal((await h.itemRow(s.items[0])).quantity, 2);
    assert.equal((await h.sessionRow(s.id)).status, "Reconciled");
    await h.post(s, "reconcile", { claimId: "mine", items: [{ itemId: s.items[0], quantity: 0 }] });
    assert.equal((await h.itemRow(s.items[0])).quantity, 2);
  });

  test("needs the recorded claim", async () => {
    const s = await lateSession(1);
    assert.equal((await h.post(s, "reconcile", { claimId: "theirs" })).status, 409);
    assert.equal((await h.post(s, "reconcile", {})).status, 409);
    assert.deepEqual(await h.states(...s.items), ["Locked"]);
  });

  test("unconfirmed stays Locked; an invalid body changes nothing", async () => {
    const s = await lateSession(2);
    assert.equal((await h.post(s, "reconcile", { claimId: "mine", items: [{ itemId: "nope" }] })).status, 400);
    assert.deepEqual(await h.states(...s.items), ["Locked", "Locked"]);
    await h.post(s, "reconcile", { claimId: "mine", items: [{ itemId: s.items[0], unconfirmed: true }] });
    assert.deepEqual(await h.states(...s.items), ["Locked", "Stored"]);
  });

  test("never changes an item an administrator settled", async () => {
    const s = await lateSession(2, { quantity: 5 });
    await h.sql([
      "UPDATE canonical_items SET vault_state = 'Stored', checked_out_to_session_id = NULL WHERE id = ?",
      s.items[0],
    ]);
    await h.post(s, "reconcile", { claimId: "mine", items: [{ itemId: s.items[0], quantity: 1 }] });
    assert.equal((await h.itemRow(s.items[0])).quantity, 5);
    assert.deepEqual(await h.states(...s.items), ["Stored", "Stored"]);
    const settled = await lateSession(1);
    await h.sql([
      "UPDATE canonical_items SET vault_state = 'Consumed', checked_out_to_session_id = NULL WHERE id = ?",
      settled.items[0],
    ]);
    assert.equal((await h.post(settled, "reconcile", { claimId: "mine" })).status, 409);
    assert.deepEqual(await h.states(...settled.items), ["Consumed"]);
  });

  test("works while another session is active", async () => {
    const s = await lateSession(1);
    const item = await h.makeItem(s.player);
    const next = await h.checkout(s.player, [item]);
    assert.equal(next.status, 200);
    assert.equal((await h.post(s, "reconcile", { claimId: "mine" })).status, 200);
    assert.deepEqual(await h.states(s.items[0], item), ["Stored", "CheckedOut"]);
  });
});

describe("concurrency", () => {
  test("simultaneous checkouts: one winner, never a 500", async () => {
    for (let round = 0; round < 20; round++) {
      const player = await h.makePlayer();
      const items = [await h.makeItem(player), await h.makeItem(player)];
      const results = await Promise.all(
        Array.from({ length: 8 }, (_, i) => h.checkout(player, [items[i % 2]])),
      );
      const statuses = results.map((r) => r.status);
      assert.equal(statuses.filter((s) => s === 200).length, 1, statuses.join());
      assert.ok(statuses.every((s) => s === 200 || s === 400 || s === 409), statuses.join());
      assert.deepEqual((await h.states(...items)).sort(), ["CheckedOut", "Stored"]);
    }
  });

  test("simultaneous claims have one winner", async () => {
    for (let round = 0; round < 20; round++) {
      const s = await h.session(1);
      const results = await Promise.all(Array.from({ length: 8 }, (_, i) => h.post(s, "claim", { claimId: `c${i}` })));
      assert.equal(results.filter((r) => r.status === 200).length, 1);
    }
  });

  test("simultaneous reconciles and heartbeats return each item once", async () => {
    for (let round = 0; round < 20; round++) {
      const s = await h.session(3, { quantity: 9 });
      const items = s.items.map((itemId) => ({ itemId, quantity: 5 }));
      const results = await Promise.all([
        h.post(s, "reconcile", { items }),
        h.post(s, "heartbeat", { items }),
        h.post(s, "reconcile", { items }),
      ]);
      assert.ok(results.every((r) => r.status === 200 || r.status === 404), results.map((r) => r.status).join());
      assert.deepEqual(await h.states(...s.items), ["Stored", "Stored", "Stored"]);
    }
  });
});

describe("who may call", () => {
  test("bad, revoked and 90-days-idle tokens are 401", async () => {
    const path = "/api/players/me/items";
    assert.equal((await h.api("GET", path)).status, 401);
    assert.equal((await h.api("GET", path, { token: "wrong" })).status, 401);
    const player = await h.makePlayer();
    assert.equal((await h.api("GET", path, { token: player.token })).status, 200);
    await h.sql([
      "UPDATE adapter_tokens SET last_used_at = datetime('now', '-91 days'), created_at = datetime('now', '-91 days') WHERE player_id = ?",
      player.id,
    ]);
    assert.equal((await h.api("GET", path, { token: player.token })).status, 401);
    const other = await h.makePlayer();
    await h.sql(["UPDATE adapter_tokens SET revoked_at = CURRENT_TIMESTAMP WHERE player_id = ?", other.id]);
    assert.equal((await h.api("GET", path, { token: other.token })).status, 401);
  });

  test("a link works for its own game only", async () => {
    const s = await h.session(1);
    const stardew = await h.makeToken(s.player.id, "stardew");
    const as = { token: stardew };
    assert.equal((await h.api("GET", `/api/sessions/${s.id}`, as)).status, 403);
    for (const [action, body] of [["claim", { claimId: "x" }], ["heartbeat", {}], ["reconcile", {}]]) {
      assert.equal((await h.post(s, action, body, as)).status, 403, action);
    }
    assert.equal((await h.sessionRow(s.id)).claim_id, null, "a refused claim is rolled back");
    assert.equal((await h.api("POST", "/api/games/minecraft/eligibility", as)).status, 403);
    assert.equal((await h.checkout({ token: stardew }, s.items)).status, 403);
    assert.deepEqual(await h.states(...s.items), ["CheckedOut"]);
  });

  test("a game server acts only for players who approved it, in its game", async () => {
    const player = await h.makePlayer();
    const item = await h.makeItem(player);
    const server = await h.makeServer();
    const body = { gameId: "minecraft", itemIds: [item] };
    const as = { server: { ...server, player: player.id } };
    assert.equal((await h.api("POST", "/api/sessions", { ...as, body })).status, 403);
    await h.approve(server, player);
    assert.equal((await h.api("POST", "/api/sessions", { server, body })).status, 403, "no player header");
    assert.equal((await h.api("POST", "/api/sessions", { server: { secret: "no", player: player.id }, body })).status, 401);
    assert.equal((await h.api("POST", "/api/games/stardew/eligibility", as)).status, 403);
    assert.equal((await h.api("POST", "/api/sessions", { ...as, body })).status, 200);
    await h.sql([
      "UPDATE server_grants SET last_used_at = datetime('now', '-91 days'), created_at = datetime('now', '-91 days') WHERE server_id = ?",
      server.id,
    ]);
    assert.equal((await h.api("GET", "/api/players/me/items", as)).status, 403);
  });
});
