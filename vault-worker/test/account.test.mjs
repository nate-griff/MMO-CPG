// The player's own record, wallet and vault capacity.
import assert from "node:assert/strict";
import { test } from "node:test";
import { api, balanceOf, makeItem, makePlayer, makeSession, sql } from "./harness.mjs";
import { ledgerOf, makeApprovedServer, start } from "./seed-game.mjs";

const reads = ["/api/players/me", "/api/players/me/wallet", "/api/players/me/vault-capacity"];
const buySlots = (options) => api("POST", "/api/players/me/vault-capacity/purchase", options);

test("me names the player, with an avatar only if there is one", async () => {
  const player = await makePlayer();
  const me = await api("GET", "/api/players/me", { token: player.token });
  assert.equal(me.status, 200);
  assert.equal(me.headers.get("content-type"), "application/json");
  assert.deepEqual(me.body, { id: player.id, username: player.id });
  await sql(["UPDATE players SET avatar_url = 'https://example.com/a.png' WHERE id = ?", player.id]);
  assert.equal((await api("GET", "/api/players/me", { token: player.token })).body.avatarUrl, "https://example.com/a.png");
});

test("every kind of player credential may read; none is a 401", async () => {
  const { game, player } = await start();
  const session = await makeSession(player.id);
  const server = await makeApprovedServer(game, player);
  for (const path of reads) {
    for (const options of [{ token: player.token }, { session }, { server }]) {
      assert.equal((await api("GET", path, options)).status, 200, path);
    }
    for (const options of [{}, { token: "wrong" }]) {
      const refused = await api("GET", path, options);
      assert.deepEqual([refused.status, refused.body], [401, "unauthorized"], path);
    }
  }
});

test("a dashboard sign-in counts before a mod's token", async () => {
  const [browser, mod] = [await makePlayer(), await makePlayer()];
  const both = await api("GET", "/api/players/me", { session: await makeSession(browser.id), token: mod.token });
  assert.equal(both.body.id, browser.id);
});

test("a mod's token ends after 90 days without use, not 90 days after it was made", async () => {
  for (const [created, used, status] of [["-200 days", "-91 days", 401], ["-200 days", "-89 days", 200], ["-91 days", null, 401], ["-1 days", null, 200]]) {
    const player = await makePlayer();
    await sql(["UPDATE adapter_tokens SET created_at = datetime('now', ?), last_used_at = datetime('now', ?) WHERE player_id = ?", created, used, player.id]);
    assert.equal((await api("GET", "/api/players/me", { token: player.token })).status, status, `${created}, ${used}`);
  }
});

// A mod drops its link on a 401 or 403, so a fault in the vault must not look like one.
test("a database fault is a 500, not a refused credential", async () => {
  const { game, player } = await start();
  const server = await makeApprovedServer(game, player);
  for (const [table, who] of [["adapter_tokens", { token: player.token }], ["game_servers", { server }], ["server_grants", { server }]]) {
    await sql([`ALTER TABLE ${table} RENAME TO hidden_table`]);
    try {
      assert.equal((await api("GET", "/api/players/me", who)).status, 500, table);
    } finally {
      await sql([`ALTER TABLE hidden_table RENAME TO ${table}`]);
    }
    assert.equal((await api("GET", "/api/players/me", who)).status, 200, table);
  }
});

test("wallet answers the balance", async () => {
  const player = await makePlayer({ balance: 1234 });
  assert.deepEqual((await api("GET", "/api/players/me/wallet", { token: player.token })).body, { balance: 1234 });
});

test("a player with no wallet or capacity row is a server error, not a zero", async () => {
  const player = await makePlayer();
  const session = await makeSession(player.id);
  await sql(["DELETE FROM wallets WHERE player_id = ?", player.id]);
  const wallet = await api("GET", "/api/players/me/wallet", { session });
  assert.deepEqual([wallet.status, wallet.body], [500, "failed to load wallet"]);
  const purchase = await buySlots({ session });
  assert.deepEqual([purchase.status, purchase.body], [500, "failed to load wallet"]);
  await sql(["DELETE FROM vault_capacities WHERE player_id = ?", player.id]);
  const capacity = await api("GET", "/api/players/me/vault-capacity", { session });
  assert.deepEqual([capacity.status, capacity.body], [500, "failed to load vault capacity"]);
});

test("capacity counts stored and checked-out items, and prices the next band", async () => {
  const player = await makePlayer({ slots: 25 });
  for (const vaultState of ["Stored", "CheckedOut", "Locked", "Consumed"]) await makeItem(player, { vaultState });
  const read = async () => (await api("GET", "/api/players/me/vault-capacity", { token: player.token })).body;
  assert.deepEqual(await read(), { slots: 25, used: 2, nextBandCost: 50, atMax: false, slotsPerBand: 5 });
  // 50 * 1.15^(band-1), rounded. Below the starting slots it is still band 1.
  for (const [slots, cost] of [[10, 50], [29, 50], [30, 57], [35, 66], [40, 76], [125, 818]]) {
    await sql(["UPDATE vault_capacities SET slots = ? WHERE player_id = ?", slots, player.id]);
    assert.equal((await read()).nextBandCost, cost, `${slots} slots`);
  }
  await sql(["UPDATE vault_capacities SET slots = 1000 WHERE player_id = ?", player.id]);
  assert.deepEqual(await read(), { slots: 1000, used: 2, nextBandCost: 0, atMax: true, slotsPerBand: 5 });
});

test("buying slots takes the band's price and records it", async () => {
  const player = await makePlayer({ balance: 110 });
  const session = await makeSession(player.id);
  await makeItem(player);
  const first = await buySlots({ session });
  assert.equal(first.status, 200);
  assert.deepEqual(first.body, { slots: 30, used: 1, balance: 60 });
  assert.deepEqual((await buySlots({ session })).body, { slots: 35, used: 1, balance: 3 });
  assert.deepEqual(await ledgerOf(player), [
    { amount: -50, balance_after: 60, reason: "slot_purchase", vouched_by: "vault" },
    { amount: -57, balance_after: 3, reason: "slot_purchase", vouched_by: "vault" },
  ]);
  const poor = await buySlots({ session });
  assert.deepEqual([poor.status, poor.body], [400, "insufficient balance"]);
  assert.equal(await balanceOf(player), 3);
  assert.equal((await ledgerOf(player)).length, 2);
});

test("no slots are sold past the maximum", async () => {
  const player = await makePlayer({ balance: 1_000_000, slots: 1000 });
  const refused = await buySlots({ session: await makeSession(player.id) });
  assert.deepEqual([refused.status, refused.body], [400, "vault capacity already at maximum"]);
  assert.equal(await balanceOf(player), 1_000_000);
});

test("only a dashboard sign-in may buy slots", async () => {
  const { game, player } = await start({ balance: 1000 });
  const server = await makeApprovedServer(game, player);
  for (const options of [{}, { token: player.token }, { server }]) {
    const refused = await buySlots(options);
    assert.deepEqual([refused.status, refused.body], [401, "unauthorized"]);
  }
  assert.equal(await balanceOf(player), 1000);
});

test("purchases at the same moment never overspend", async () => {
  const player = await makePlayer({ balance: 107 });
  const session = await makeSession(player.id);
  const answers = await Promise.all(Array.from({ length: 8 }, () => buySlots({ session })));
  assert.equal(answers.filter((a) => a.status === 200).length, 2);
  assert.equal(await balanceOf(player), 0);
});
