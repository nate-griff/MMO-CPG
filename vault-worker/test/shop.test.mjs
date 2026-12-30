// Prices, buying, selling from the vault, selling straight from the game, and the refused-mods list.
import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { test } from "node:test";
import { api, balanceOf, itemRow, makeItem, makePlayer, makeSession, makeToken, sql } from "./harness.mjs";
import { itemsOf, ledgerOf, makeApprovedServer, nearMax, newKey, post, start } from "./seed-game.mjs";

const buy = (game, player, quantity = 1, subcategory = "Coal", options) => post(`/api/shop/${game}/buy`, player, { subcategory, quantity }, options);
const sell = (game, player, quantity = 1, subcategory = "Coal", options) => post(`/api/shop/${game}/sell`, player, { subcategory, quantity }, options);
const sellDirect = (game, player, quantity = 1, nativeItemId = "t:coal", options) => post(`/api/shop/${game}/sell-direct`, player, { nativeItemId, quantity }, options);
const storeCoal = (game, player, quantity, more = {}) => makeItem(player, { category: "Material", subcategory: "Coal", material: null, stats: {}, game, quantity, ...more });
const setPrice = (game, sellPrice, buyPrice) => sql([`UPDATE shop_listings SET sell_price = ${sellPrice}, buy_price = ${buyPrice} WHERE game_id = ? AND subcategory = 'Coal'`, game]);
const refusedAs = (answer, status, text) => assert.deepEqual([answer.status, answer.body], [status, text]);

test("anyone may read prices, sorted, with the native id where the catalog has one", async () => {
  const { game } = await start();
  const list = await api("GET", `/api/shop/${game}`);
  assert.equal(list.status, 200);
  assert.deepEqual(list.body, [
    { category: "Material", subcategory: "Coal", sellPrice: 35, buyPrice: 72, nativeItemId: "t:coal" },
    { category: "Material", subcategory: "Ghost", sellPrice: 1, buyPrice: 3 },
  ]);
  const none = await api("GET", "/api/shop/nothing-here");
  assert.deepEqual([none.status, none.body], [200, []]);
  assert.ok((await api("GET", "/api/shop/minecraft")).body.some((l) => l.nativeItemId === "minecraft:coal"));
});

test("a mapping with a material does not name a listing", async () => {
  const { game } = await start();
  await sql(["INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price) VALUES (?, ?, 'Weapon', 'Sword', 1, 2)", randomUUID(), game]);
  const sword = (await api("GET", `/api/shop/${game}`)).body.find((l) => l.subcategory === "Sword");
  assert.ok(!("nativeItemId" in sword));
});

test("anyone may read a game's refused mods, and which are unblocked", async () => {
  const list = await api("GET", "/api/mods/stardew");
  assert.equal(list.status, 200);
  assert.deepEqual(list.body.map((m) => m.id), [
    "DLX.QuickSave", "tbonehunter.QuickSaveAutomated", "NoobSama101.MultiSaveCheckpoint", "NoobSama101.MultiSaveCheckpointQuickSaveEdition", "Omegasis.SaveAnywhere",
  ]);
  assert.deepEqual(list.body[0], { id: "DLX.QuickSave", name: "Quick Save", reason: "Saves during the day on a key press, and can load that save again.", blocked: true });
  await sql(["INSERT INTO unblocked_mods (game_id, mod_id) VALUES ('stardew', 'Omegasis.SaveAnywhere')"]);
  const after = (await api("GET", "/api/mods/stardew")).body;
  assert.deepEqual(after.map((m) => m.blocked), [true, true, true, true, false]);
  await sql(["DELETE FROM unblocked_mods WHERE mod_id = 'Omegasis.SaveAnywhere'"]);
  assert.deepEqual((await api("GET", "/api/mods/minecraft")).body, []);
});

test("buying debits the wallet and mints one stack", async () => {
  const { game, player } = await start({ balance: 1000 });
  const answer = await buy(game, player, 3);
  assert.equal(answer.status, 200);
  assert.deepEqual(answer.body, { balance: 784 });
  assert.deepEqual((await buy(game, player, 2)).body, { balance: 640 });
  const rows = await itemsOf(player);
  assert.equal(rows.length, 1);
  const { id, created_at, ...row } = rows[0];
  assert.deepEqual(row, {
    owner_id: player.id, category: "Material", subcategory: "Coal", tier: 2, material: null, element: null, stats_json: "{}", quantity: 5,
    origin_game: game, origin_item_id: "shop:Coal", tags_json: "[]", vault_state: "Stored", checked_out_to_game_id: null, checked_out_to_session_id: null, vouched_by: "vault",
  });
  assert.deepEqual(await ledgerOf(player), [
    { amount: -216, balance_after: 784, reason: "shop_buy", vouched_by: "vault" },
    { amount: -144, balance_after: 640, reason: "shop_buy", vouched_by: "vault" },
  ]);
});

test("a listing with no catalog entry is bought at tier 1", async () => {
  const { game, player } = await start({ balance: 3 });
  assert.deepEqual((await buy(game, player, 1, "Ghost")).body, { balance: 0 });
  assert.equal((await itemsOf(player))[0].tier, 1);
});

test("a purchase joins neither an imported stack nor a checked-out one", async () => {
  const { game, player } = await start({ balance: 1000 });
  await storeCoal(game, player, 9);
  await buy(game, player);
  await sql(["UPDATE canonical_items SET vault_state = 'CheckedOut' WHERE owner_id = ? AND origin_item_id = 'shop:Coal'", player.id]);
  await buy(game, player);
  assert.deepEqual((await itemsOf(player)).map((i) => i.quantity), [9, 1, 1]);
});

test("a purchase does not join one from before the vault recorded who vouched for it", async () => {
  const { game, player } = await start({ balance: 1000 });
  await storeCoal(game, player, 5, { originItemId: "shop:Coal" });
  await buy(game, player, 2);
  assert.deepEqual((await itemsOf(player)).map((i) => [i.vouched_by, i.quantity]), [["client", 5], ["vault", 2]]);
});

test("a purchase can be checked out under the game's own name for it", async () => {
  const { player } = await start({ balance: 1000 });
  const token = await makeToken(player.id, "minecraft");
  await buy("minecraft", { token }, 3);
  const [bought] = await itemsOf(player);
  const { id } = (await api("POST", "/api/sessions", { token, body: { gameId: "minecraft", itemIds: [bought.id] } })).body;
  const { items } = (await api("GET", `/api/sessions/${id}`, { token })).body;
  assert.deepEqual(items.map((i) => [i.nativeItemId, i.item.quantity]), [["minecraft:coal", 3]]);
});

test("refused purchases take no coins and mint nothing", async () => {
  const { game, player } = await start({ balance: 100, slots: 1 });
  refusedAs(await buy(game, player, 1, "Nope"), 400, "item not buyable");
  refusedAs(await buy(game, player, 2), 400, "insufficient balance");
  await makeItem(player);
  refusedAs(await buy(game, player), 400, "vault full");
  await setPrice(game, 1, "4611686018427387904");
  refusedAs(await buy(game, player, 10_000), 400, "purchase cost is too large");
  assert.equal(await balanceOf(player), 100);
  assert.deepEqual(await ledgerOf(player), []);
  assert.equal((await itemsOf(player)).length, 1);
});

test("a full vault still buys more of a stack it holds", async () => {
  const { game, player } = await start({ balance: 144, slots: 1 });
  await buy(game, player);
  assert.deepEqual((await buy(game, player)).body, { balance: 0 });
});

test("a bought stack too large to count is a server error and is not paid for", async () => {
  const { game, player } = await start({ balance: 10_000 });
  await buy(game, player);
  await sql([`UPDATE canonical_items SET quantity = ${nearMax} WHERE owner_id = ?`, player.id]);
  refusedAs(await buy(game, player, 100), 500, "failed to stack purchased item");
  assert.equal(await balanceOf(player), 9928);
});

test("selling takes the oldest rows first and pays once", async () => {
  const { game, player } = await start();
  const [old, middle, recent] = [await storeCoal(game, player, 5), await storeCoal(game, player, 5), await storeCoal(game, player, 5)];
  await sql(
    ["UPDATE canonical_items SET created_at = '2020-01-01 00:00:00', vouched_by = 'vault' WHERE id = ?", recent],
    ["UPDATE canonical_items SET created_at = '2021-01-01 00:00:00', vouched_by = 'server:s' WHERE id = ?", old],
  );
  const answer = await sell(game, player, 7);
  assert.equal(answer.status, 200);
  assert.deepEqual(answer.body, { balance: 245 });
  assert.equal(await itemRow(recent), undefined);
  assert.equal((await itemRow(old)).quantity, 3);
  assert.equal((await itemRow(middle)).quantity, 5);
  await sell(game, player, 8);
  assert.deepEqual(await itemsOf(player), []);
  // Each payout is only as trusted as the least trusted row it drew on.
  assert.deepEqual(await ledgerOf(player), [
    { amount: 245, balance_after: 245, reason: "shop_sell", vouched_by: "server:s" },
    { amount: 280, balance_after: 525, reason: "shop_sell", vouched_by: "client" },
  ]);
});

test("coins from selling a purchase stay vouched for by the vault", async () => {
  const { game, player } = await start({ balance: 72 });
  await buy(game, player);
  await sell(game, player);
  assert.equal((await ledgerOf(player))[1].vouched_by, "vault");
});

test("a sale is as trusted as the least trusted row it draws on", async () => {
  for (const [rows, quantity, want] of [
    [["vault", "client"], 15, "client"],
    [["client", "vault"], 15, "client"],
    [["vault", "server:s1"], 15, "server:s1"],
    [["server:s1", "client"], 15, "client"],
    [["vault", "client"], 10, "vault"],
  ]) {
    const { game, player } = await start();
    for (const [i, source] of rows.entries()) {
      const id = await storeCoal(game, player, 10);
      await sql(["UPDATE canonical_items SET vouched_by = ?, created_at = ? WHERE id = ?", source, `202${i}-01-01 00:00:00`, id]);
    }
    await sell(game, player, quantity);
    assert.equal((await ledgerOf(player))[0].vouched_by, want, `${rows} ${quantity}`);
  }
});

test("coins from a game server's direct sale name the server", async () => {
  const { game, player } = await start();
  const server = await makeApprovedServer(game, player);
  assert.equal((await api("POST", `/api/shop/${game}/sell-direct`, { server, body: { nativeItemId: "t:coal", quantity: 1 } })).status, 200);
  assert.equal((await ledgerOf(player))[0].vouched_by, `server:${server.id}`);
});

test("stacks whose sum is too large to count can still be sold from", async () => {
  const { game, player } = await start();
  for (let i = 0; i < 2; i++) await storeCoal(game, player, 1);
  await sql([`UPDATE canonical_items SET quantity = ${nearMax} WHERE owner_id = ?`, player.id]);
  assert.deepEqual((await sell(game, player, 1)).body, { balance: 35 });
  const left = await sql([`SELECT CAST(${nearMax} - quantity AS TEXT) AS sold FROM canonical_items WHERE owner_id = ? ORDER BY 1`, player.id]);
  assert.deepEqual(left[0].map((r) => r.sold), ["0", "1"]);
});

test("refused sales change nothing", async () => {
  const { game, player } = await start();
  await storeCoal(game, player, 5);
  await storeCoal(game, player, 50, { vaultState: "Locked" });
  await storeCoal(game, player, 50, { vaultState: "CheckedOut" });
  await storeCoal("minecraft", player, 50);
  await storeCoal(game, await makePlayer(), 50);
  const before = await itemsOf(player);
  refusedAs(await sell(game, player, 6), 400, "insufficient quantity in vault");
  refusedAs(await sell(game, player, 1, "Stone"), 400, "item not sellable");
  await setPrice(game, "4611686018427387904", "4611686018427387905");
  refusedAs(await sell(game, player, 5), 400, "sale payout is too large");
  refusedAs(await sell(game, player, 6), 400, "insufficient quantity in vault");
  refusedAs(await sellDirect(game, player, 5), 400, "sale payout is too large");
  assert.deepEqual(await itemsOf(player), before);
  assert.equal(await balanceOf(player), 0);
  assert.deepEqual(await ledgerOf(player), []);
});

test("a listing with a sell price of 0 is only sold, never bought back", async () => {
  const { game, player } = await start({ balance: 100 });
  await setPrice(game, 0, 72);
  await storeCoal(game, player, 5);

  refusedAs(await sell(game, player, 1), 400, "item not sellable");
  refusedAs(await sellDirect(game, player, 1), 400, "item not sellable");
  assert.equal(await balanceOf(player), 100);
  assert.deepEqual((await itemsOf(player)).map((i) => i.quantity), [5]);
  assert.equal((await buy(game, player)).status, 200);
});

test("a wallet too full to pay into is a server error and keeps the items", async () => {
  const { game, player } = await start();
  await storeCoal(game, player, 5);
  await sql([`UPDATE wallets SET balance = ${nearMax} WHERE player_id = ?`, player.id]);
  refusedAs(await sell(game, player, 5), 500, "failed to credit wallet");
  refusedAs(await sellDirect(game, player, 5), 500, "failed to credit wallet");
  assert.equal((await itemsOf(player))[0].quantity, 5);
  assert.deepEqual(await ledgerOf(player), []);
  const [[{ same }]] = await sql([`SELECT COUNT(*) AS same FROM wallets WHERE player_id = ? AND balance = ${nearMax}`, player.id]);
  assert.equal(same, 1);
});

test("a missing wallet is a server error", async () => {
  const { game, player } = await start();
  await storeCoal(game, player, 5);
  await sql(["DELETE FROM wallets WHERE player_id = ?", player.id]);
  refusedAs(await buy(game, player), 500, "failed to load wallet");
  refusedAs(await sell(game, player), 500, "failed to credit wallet");
  refusedAs(await sellDirect(game, player), 500, "failed to credit wallet");
  assert.equal((await itemsOf(player))[0].quantity, 5);
});

test("selling straight from the game pays without touching the vault", async () => {
  const { game, player } = await start();
  const answer = await sellDirect(game, player, 64);
  assert.equal(answer.status, 200);
  assert.deepEqual(answer.body, { balance: 2240 });
  const server = await makeApprovedServer(game, player);
  await api("POST", `/api/shop/${game}/sell-direct`, { server, body: { nativeItemId: "t:coal", quantity: 1 } });
  assert.deepEqual(await itemsOf(player), []);
  assert.deepEqual(await ledgerOf(player), [
    { amount: 2240, balance_after: 2240, reason: "shop_sell_direct", vouched_by: "client" },
    { amount: 35, balance_after: 2275, reason: "shop_sell_direct", vouched_by: `server:${server.id}` },
  ]);
  refusedAs(await sellDirect(game, player, 1, "t:none"), 400, "unsupported item");
  refusedAs(await sellDirect(game, player, 1, "t:stone"), 400, "item not sellable");
});

for (const [name, item] of [["buy", { subcategory: "Coal" }], ["sell", { subcategory: "Coal" }], ["sell-direct", { nativeItemId: "t:coal" }]]) {
  const send = (game, options) => api("POST", `/api/shop/${game}/${name}`, options);

  test(`${name} refuses a bad body or quantity`, async () => {
    const { game, player } = await start({ balance: 1000 });
    await storeCoal(game, player, 5);
    const quantities = [0, -1, 10_001, 1.5, "1", null, undefined].map((quantity) => JSON.stringify({ ...item, quantity }));
    const large = JSON.stringify({ ...item, quantity: 1, pad: "x".repeat(1 << 20) });
    for (const raw of ["", "{", "[]", "null", '{"subcategory":5,"nativeItemId":5,"quantity":1}', large, ...quantities]) {
      refusedAs(await send(game, { token: player.token, raw }), 400, "invalid request body");
    }
    assert.equal(await balanceOf(player), 1000);
  });

  test(`${name} takes 10,000 at once`, async (t) => {
    // The selling limits start lower than the most one request may trade.
    const set = (perMinute) => sql(["UPDATE economy_config SET sell_items_per_minute = ?", perMinute]);
    await set(10_000);
    t.after(() => set(2000));
    const { game, player } = await start({ balance: 720_000 });
    await storeCoal(game, player, 10_000);
    assert.equal((await send(game, { token: player.token, body: { ...item, quantity: 10_000 } })).status, 200);
  });

  test(`${name} is only for the caller's own game, except from the dashboard`, async () => {
    const { game, player } = await start({ balance: 1000 });
    await storeCoal(game, player, 5);
    const body = { ...item, quantity: 1 };
    for (const options of [{ token: await makeToken(player.id, "other") }, { server: await makeApprovedServer("other", player) }]) {
      refusedAs(await send(game, { ...options, body }), 403, "this link is for another game");
      refusedAs(await send(game, { ...options, raw: "{" }), 403, "this link is for another game");
    }
    refusedAs(await send(game, { body }), 401, "unauthorized");
    assert.equal(await balanceOf(player), 1000);
    assert.equal((await send(game, { session: await makeSession(player.id), body })).status, 200);
  });

  test(`${name} with a repeated key acts once`, async () => {
    const { game, player } = await start({ balance: 1000 });
    await storeCoal(game, player, 5);
    const key = newKey();
    const body = { ...item, quantity: 1 };
    const copies = await Promise.all(Array.from({ length: 6 }, () => send(game, { token: player.token, body, ...key })));
    for (const copy of copies) assert.deepEqual([copy.status, copy.body], [200, copies[0].body]);
    assert.equal((await ledgerOf(player)).length, 1);
    refusedAs(await send(game, { token: player.token, body: { ...item, quantity: 2 }, ...key }), 409, "idempotency key already used for another request");
    const other = await makePlayer({ game, balance: 1000 });
    refusedAs(await send(game, { token: other.token, body, ...key }), 409, "idempotency key already used for another request");
    refusedAs(await send(game, { token: player.token, body, headers: { "Idempotency-Key": "bad" } }), 400, "invalid idempotency key");
    assert.equal((await ledgerOf(player)).length, 1);
  });
}

test("a refused purchase is judged afresh when its key is sent again", async () => {
  const { game, player } = await start();
  const key = newKey();
  refusedAs(await buy(game, player, 1, "Coal", key), 400, "insufficient balance");
  await sql(["UPDATE wallets SET balance = 72 WHERE player_id = ?", player.id]);
  assert.deepEqual((await buy(game, player, 1, "Coal", key)).body, { balance: 0 });
});

test("sales at the same moment never sell an item twice", async () => {
  const { game, player } = await start();
  await storeCoal(game, player, 3);
  await storeCoal(game, player, 2);
  const answers = await Promise.all(Array.from({ length: 12 }, () => sell(game, player)));
  assert.equal(answers.filter((a) => a.status === 200).length, 5);
  assert.equal(await balanceOf(player), 5 * 35);
  assert.deepEqual(await itemsOf(player), []);
});

test("one player writing far faster than play is told to slow down, and can still finish a session", async () => {
  const player = await makePlayer();
  const other = await makePlayer();
  const eligibility = (token) => api("POST", "/api/games/minecraft/eligibility", { token });
  let limited;
  for (let i = 0; i < 20 && !limited; i++) {
    const answers = await Promise.all(Array.from({ length: 50 }, () => eligibility(player.token)));
    limited = answers.find((r) => r.status === 429);
  }
  assert.ok(limited, "never limited");
  assert.equal((await eligibility(other.token)).status, 200);
  const report = await api("POST", "/api/sessions/none/reconcile", { token: player.token, body: {} });
  assert.equal(report.status, 404);
});
