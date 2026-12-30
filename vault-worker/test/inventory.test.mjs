// Listing items, and importing, previewing and holding what a game reports.
import assert from "node:assert/strict";
import { test } from "node:test";
import { api, itemRow, makeItem, makePlayer, makeSession, makeToken, sql } from "./harness.mjs";
import { itemsOf, makeApprovedServer, nearMax, newKey, post, start } from "./seed-game.mjs";

const importPath = "/api/players/me/items/import";
const previewPath = `${importPath}/preview`;
const holdPath = `${importPath}/hold`;
const coal = (quantity, more = {}) => ({ nativeItemId: "t:coal", quantity, ...more });
const sword = (more = {}) => ({ nativeItemId: "t:sword", quantity: 1, ...more });
const doImport = (game, player, items, options) => post(importPath, player, { gameId: game, items }, options);
const preview = (game, player, items, options) => post(previewPath, player, { gameId: game, items }, options);
const hold = (game, player, items, options) => post(holdPath, player, { gameId: game, items }, options);
const reasons = (answer) => answer.body.rejected.map((r) => r.reason);

test("an empty vault lists as []", async () => {
  const player = await makePlayer();
  const list = await api("GET", "/api/players/me/items", { token: player.token });
  assert.equal(list.status, 200);
  assert.deepEqual(list.body, []);
});

test("items list every state but Consumed, and only the player's own", async () => {
  const player = await makePlayer();
  await makeItem(await makePlayer());
  const id = await makeItem(player, { tags: ["enchant:x:1"], stats: { power: 1.5, durability: 0.8 } });
  const bare = await makeItem(player, { vaultState: "Locked", material: null, stats: {} });
  await makeItem(player, { vaultState: "Consumed" });
  const { body } = await api("GET", "/api/players/me/items", { token: player.token });
  const common = { ownerId: player.id, category: "Weapon", subcategory: "Sword", tier: 4, quantity: 1, originGame: "minecraft", originItemId: "x", vouchedBy: "client" };
  assert.deepEqual(body, [
    { ...common, id, material: "Iron", stats: { power: 1.5, durability: 0.8 }, tags: ["enchant:x:1"], vaultState: "Stored" },
    { ...common, id: bare, stats: {}, tags: [], vaultState: "Locked" },
  ]);
});

test("gameId adds that game's name for each item it knows, even to another game's mod", async () => {
  const { game, player } = await start();
  await makeItem(player);
  await makeItem(player, { category: "Material", subcategory: "Coal", material: null });
  await makeItem(player, { material: "Mithril" });
  for (const token of [player.token, await makeToken(player.id, "other")]) {
    const { body } = await api("GET", `/api/players/me/items?gameId=${game}`, { token });
    assert.deepEqual(body.map((i) => i.nativeItemId), ["t:sword", "t:coal", undefined]);
  }
  const plain = await api("GET", "/api/players/me/items?gameId=", { token: player.token });
  assert.ok(plain.body.every((i) => !("nativeItemId" in i)));
});

test("an item with unreadable stats fails the list", async () => {
  const player = await makePlayer();
  const id = await makeItem(player);
  await sql(["UPDATE canonical_items SET stats_json = 'nope' WHERE id = ?", id]);
  const list = await api("GET", "/api/players/me/items", { token: player.token });
  assert.deepEqual([list.status, list.body], [500, "failed to convert items"]);
});

test("the seeded Minecraft catalog imports", async () => {
  const player = await makePlayer();
  const { body } = await doImport("minecraft", player, [{ nativeItemId: "minecraft:iron_sword", quantity: 1 }]);
  assert.equal(body.imported[0].subcategory, "Sword");
});

test("import mints items with tier, tags and durability", async () => {
  const { game, player } = await start();
  const answer = await doImport(game, player, [
    sword({ currentDurability: 125, maxDurability: 250, enchantments: [{ id: "minecraft:sharpness", level: 5 }, { id: "a<b>&", level: 300 }, { id: "neg", level: -3 }] }),
    coal(64),
    { nativeItemId: "t:unknown", quantity: 1 },
  ]);
  assert.equal(answer.status, 200);
  const [first, second] = answer.body.imported;
  assert.deepEqual(first, {
    id: first.id, ownerId: player.id, category: "Weapon", subcategory: "Sword", tier: 10, material: "Iron",
    stats: { durability: 0.5 }, quantity: 1, originGame: game, originItemId: "t:sword",
    tags: ["enchant:minecraft:sharpness:5", "enchant:a<b>&:255", "enchant:neg:0"], vaultState: "Stored", vouchedBy: "client",
  });
  assert.deepEqual(second, {
    id: second.id, ownerId: player.id, category: "Material", subcategory: "Coal", tier: 2, stats: {}, quantity: 64,
    originGame: game, originItemId: "t:coal", tags: [], vaultState: "Stored", vouchedBy: "client",
  });
  assert.match(first.id, /^[0-9a-f-]{36}$/);
  assert.deepEqual(answer.body.rejected, [{ nativeItemId: "t:unknown", reason: "unsupported item" }]);
  assert.deepEqual((await itemsOf(player)).map((i) => i.id), [first.id, second.id]);
});

test("tier adds half the enchantment levels, rounded down", async () => {
  const { game, player } = await start();
  const levels = [[1], [2], [3, 2], [-9, 4], [12]];
  const { body } = await doImport(game, player, levels.map((l) => sword({ enchantments: l.map((level) => ({ id: "e", level })) })));
  assert.deepEqual(body.imported.map((i) => i.tier), [4, 5, 6, 6, 10]);
});

test("durability is clamped to 0..1 and needs both numbers", async () => {
  const { game, player } = await start();
  const cases = [[300, 250], [-5, 250], [0, 250], [5, 0], [5, -1], [5, null], [undefined, 250]];
  const { body } = await doImport(game, player, cases.map(([currentDurability, maxDurability]) => sword({ currentDurability, maxDurability })));
  assert.deepEqual(body.imported.map((i) => i.stats.durability), [1, 0, 0, undefined, undefined, undefined, undefined]);
});

test("a quantity below 1 counts as 1, and one above 10,000 is refused", async () => {
  const { game, player } = await start();
  const answer = await doImport(game, player, [
    sword({ quantity: 0 }), sword({ quantity: -4 }), { nativeItemId: "t:sword" }, coal(10_000), coal(10_001), { nativeItemId: "t:none", quantity: 10_001 },
  ]);
  assert.deepEqual(answer.body.imported.map((i) => i.quantity), [1, 1, 1, 10_000]);
  assert.deepEqual(reasons(answer), ["quantity too large", "unsupported item"]);
});

test("stackable items of one shape share a row; durable ones never do", async () => {
  const { game, player } = await start();
  const answer = await doImport(game, player, [coal(3), coal(4), sword(), sword(), coal(1, { enchantments: [{ id: "e", level: 1 }] })]);
  const ids = answer.body.imported.map((i) => i.id);
  assert.equal(ids[0], ids[1]);
  assert.equal(answer.body.imported[1].quantity, 7);
  assert.equal(new Set(ids).size, 4);
});

test("a stack is not shared with another source, game or state", async () => {
  const { game, player } = await start();
  const server = await makeApprovedServer(game, player);
  await doImport(game, player, [coal(1)]);
  const viaServer = await api("POST", importPath, { server, body: { gameId: game, items: [coal(2)] } });
  assert.equal(viaServer.body.imported[0].vouchedBy, `server:${server.id}`);
  assert.equal(viaServer.body.imported[0].quantity, 2);
  await sql(["UPDATE canonical_items SET vault_state = 'Locked' WHERE owner_id = ?", player.id]);
  assert.equal((await doImport(game, player, [coal(5)])).body.imported[0].quantity, 5);
  assert.equal((await itemsOf(player)).length, 3);
});

test("a full vault refuses new rows but still stacks", async () => {
  const { game, player } = await start({ slots: 1 });
  const answer = await doImport(game, player, [coal(1), sword(), coal(2)]);
  assert.deepEqual(answer.body.imported.map((i) => i.quantity), [1, 3]);
  assert.deepEqual(answer.body.rejected, [{ nativeItemId: "t:sword", reason: "vault full" }]);
});

test("when the matching stack was checked out, import goes one past the limit and preview does not", async () => {
  const { game, player } = await start({ slots: 1 });
  await doImport(game, player, [coal(1)]);
  await sql(["UPDATE canonical_items SET vault_state = 'CheckedOut' WHERE owner_id = ?", player.id]);
  assert.deepEqual((await preview(game, player, [coal(2)])).body.results, [{ index: 0, nativeItemId: "t:coal", accepted: false, reason: "vault full" }]);
  assert.deepEqual(reasons(await doImport(game, player, [{ nativeItemId: "t:stone", quantity: 1 }, sword()])), ["vault full", "vault full"]);
  assert.equal((await doImport(game, player, [coal(2)])).body.imported[0].quantity, 2);
  assert.equal((await doImport(game, player, [coal(3)])).body.imported[0].quantity, 5);
  assert.equal((await itemsOf(player)).length, 2);
});

test("a stack too large to count is a server error and changes nothing", async () => {
  const { game, player } = await start();
  await doImport(game, player, [coal(1)]);
  await sql([`UPDATE canonical_items SET quantity = ${nearMax} WHERE owner_id = ?`, player.id]);
  const answers = { import: await doImport(game, player, [coal(100)]), keyed: await doImport(game, player, [sword(), coal(100)], newKey()) };
  for (const [name, answer] of Object.entries(answers)) assert.deepEqual([answer.status, answer.body], [500, "failed to import item"], name);
  const previewed = await preview(game, player, [coal(100)]);
  assert.deepEqual([previewed.status, previewed.body], [500, "failed to preview import"]);
  const [{ same }] = (await sql([`SELECT COUNT(*) AS same FROM canonical_items WHERE owner_id = ? AND quantity = ${nearMax}`, player.id]))[0];
  assert.equal(same, 1);
  assert.equal((await sql(["SELECT COUNT(*) AS n FROM canonical_items WHERE owner_id = ?", player.id]))[0][0].n, 1);
});

test("without a key, a fault keeps the items imported before it", async () => {
  const { game, player } = await start();
  await doImport(game, player, [coal(1)]);
  await sql([`UPDATE canonical_items SET quantity = ${nearMax} WHERE owner_id = ?`, player.id]);
  assert.equal((await doImport(game, player, [sword(), coal(100), sword()])).status, 500);
  assert.equal((await sql(["SELECT COUNT(*) AS n FROM canonical_items WHERE owner_id = ?", player.id]))[0][0].n, 2);
});

test("import and hold fail as one if the player has no capacity row", async () => {
  const { game, player } = await start();
  await sql(["DELETE FROM vault_capacities WHERE player_id = ?", player.id]);
  const answer = await doImport(game, player, [coal(1)]);
  assert.deepEqual([answer.status, answer.body], [500, "failed to import item"]);
  assert.equal((await hold(game, player, [coal(1)])).status, 200);
});

test("preview gives import's verdicts, adds up the batch and writes nothing", async () => {
  const { game, player } = await start({ slots: 2 });
  await doImport(game, player, [coal(1)]);
  const before = await itemsOf(player);
  const items = [coal(5), sword(), sword(), { nativeItemId: "t:none", quantity: 1 }, coal(10_001), coal(1)];
  const answer = await preview(game, player, items, newKey());
  assert.equal(answer.status, 200);
  assert.deepEqual(answer.body, {
    results: [
      { index: 0, nativeItemId: "t:coal", accepted: true },
      { index: 1, nativeItemId: "t:sword", accepted: true },
      { index: 2, nativeItemId: "t:sword", accepted: false, reason: "vault full" },
      { index: 3, nativeItemId: "t:none", accepted: false, reason: "unsupported item" },
      { index: 4, nativeItemId: "t:coal", accepted: false, reason: "quantity too large" },
      { index: 5, nativeItemId: "t:coal", accepted: true },
    ],
  });
  assert.deepEqual(await itemsOf(player), before);
  assert.deepEqual((await preview(game, player, [])).body, { results: [] });
});

test("held items are Locked rows of their own, whatever the capacity", async () => {
  const { game, player } = await start({ slots: 1 });
  await doImport(game, player, [coal(1)]);
  const answer = await hold(game, player, [coal(2), coal(2), sword({ currentDurability: 1, maxDurability: 4 }), coal(10_001), { nativeItemId: "t:none", quantity: 1 }]);
  assert.equal(answer.status, 200);
  assert.deepEqual(answer.body.held.map((i) => [i.subcategory, i.quantity, i.vaultState]), [["Coal", 2, "Locked"], ["Coal", 2, "Locked"], ["Sword", 1, "Locked"]]);
  assert.deepEqual(answer.body.held[2].stats, { durability: 0.25 });
  assert.deepEqual(reasons(answer), ["quantity too large", "unsupported item"]);
  const row = await itemRow(answer.body.held[0].id);
  assert.deepEqual([row.vault_state, row.checked_out_to_game_id, row.checked_out_to_session_id, row.vouched_by], ["Locked", game, null, "client"]);
  assert.equal((await api("GET", "/api/players/me/vault-capacity", { token: player.token })).body.used, 1);
});

test("a player may have 64 locked items and no more", async () => {
  const { game, player } = await start();
  for (let i = 0; i < 3; i++) await makeItem(player, { vaultState: "Locked" });
  const answer = await hold(game, player, Array.from({ length: 64 }, () => coal(1)));
  assert.equal(answer.body.held.length, 61);
  assert.deepEqual(reasons(answer), Array(3).fill("too many locked items"));
  assert.deepEqual(reasons(await hold(game, player, [coal(1)])), ["too many locked items"]);
});

test("an item with too much data is refused, by import, preview and hold", async () => {
  const { game, player } = await start();
  for (const enchantments of [Array(65).fill({ id: "e", level: 1 }), [{ id: "e".repeat(257), level: 1 }]]) {
    const body = { gameId: game, items: [coal(1, { enchantments })] };
    for (const path of [importPath, holdPath]) {
      assert.deepEqual((await post(path, player, body)).body.rejected.map((r) => r.reason), ["too much item data"], path);
    }
    assert.equal((await post(previewPath, player, body)).body.results[0].reason, "too much item data");
  }
  assert.equal((await itemsOf(player)).length, 0);
});

for (const [name, path] of [["import", importPath], ["preview", previewPath], ["hold", holdPath]]) {
  test(`${name} refuses a bad body`, async () => {
    const { game, player } = await start();
    const bad = [
      "", "{", "[]", '"x"', "7",
      ...[{ gameId: 5 }, { items: {} }, { items: [5] }, { items: ["x"] }, { items: [{ nativeItemId: 5 }] }, { items: [coal("1")] }, { items: [coal(1.5)] },
        { items: [coal(1, { currentDurability: "x" })] }, { items: [coal(1, { maxDurability: 1.5 })] }, { items: [coal(1, { enchantments: {} })] },
        { items: [coal(1, { enchantments: [5] })] }, { items: [coal(1, { enchantments: [{ id: 5, level: 1 }] })] }, { items: [coal(1, { enchantments: [{ id: "e", level: "1" }] })] },
      ].map((body) => JSON.stringify({ gameId: game, ...body })),
      JSON.stringify({ gameId: game, items: [], pad: "x".repeat(1 << 20) }),
    ];
    for (const raw of bad) {
      const refused = await api("POST", path, { token: player.token, raw });
      assert.deepEqual([refused.status, refused.body], [400, "invalid request body"], raw.slice(0, 100));
    }
    assert.equal((await itemsOf(player)).length, 0);
  });

  test(`${name} reads missing and null fields as empty`, async () => {
    const { game, player } = await start();
    const answer = await post(path, player, { gameId: game, items: [null, { nativeItemId: "t:coal", quantity: null, enchantments: [null] }] });
    assert.equal(answer.status, 200);
    const accepted = answer.body.results ? answer.body.results.map((r) => r.accepted) : [answer.body.rejected.length === 0, (answer.body.imported ?? answer.body.held).length === 1];
    assert.deepEqual(accepted, [false, true]);
    const none = await post(path, player, { gameId: game });
    assert.equal(none.status, 200);
    assert.ok(Object.values(none.body).every((list) => Array.isArray(list) && list.length === 0));
  });

  test(`${name} takes 64 items and no more`, async () => {
    const { game, player } = await start({ slots: 100 });
    const items = Array.from({ length: 65 }, () => coal(1));
    const refused = await post(path, player, { gameId: game, items });
    assert.deepEqual([refused.status, refused.body], [400, "too many items in one import request (max 64)"]);
    assert.equal((await post(path, player, { gameId: game, items: items.slice(1) })).status, 200);
  });

  test(`${name} is only for the caller's own game, except from the dashboard`, async () => {
    const { game, player } = await start();
    const other = await makeApprovedServer("other", player);
    const body = { gameId: game, items: [coal(1)] };
    for (const options of [{ token: await makeToken(player.id, "other") }, { server: other }]) {
      const refused = await api("POST", path, { ...options, body });
      assert.deepEqual([refused.status, refused.body], [403, "this link is for another game"]);
    }
    assert.equal((await post(path, player, { items: [] })).status, 403);
    assert.equal((await itemsOf(player)).length, 0);
    assert.equal((await api("POST", path, { session: await makeSession(player.id), body })).status, 200);
    assert.equal((await api("POST", path, { body })).status, 401);
  });

  test(`${name} is refused to a player off the allowlist`, async () => {
    const { game, player } = await start({ allowed: false });
    const refused = await post(path, player, { gameId: game, items: [coal(1)] });
    assert.deepEqual([refused.status, refused.body], [403, "this account is not allowed to use this vault"]);
  });
}

for (const [name, path, list] of [["import", importPath, "imported"], ["hold", holdPath, "held"]]) {
  test(`a repeated ${name} with the same key acts once and repeats the answer`, async () => {
    const { game, player } = await start();
    const key = newKey();
    const body = { gameId: game, items: [coal(5), sword({ enchantments: [{ id: "a", level: 1 }] }), { nativeItemId: "t:none", quantity: 1 }] };
    const first = await post(path, player, body, key);
    assert.equal(first.body[list].length, 2);
    const again = await post(path, player, body, key);
    assert.equal(again.status, 200);
    assert.equal(again.headers.get("content-type"), "application/json");
    assert.deepEqual(again.body, first.body);
    // Fields in another order, and unknown ones, are the same request.
    const reordered = JSON.stringify({ extra: 1, items: body.items.map((i) => Object.fromEntries(Object.entries(i).reverse())), gameId: game });
    assert.deepEqual((await post(path, player, undefined, { ...key, raw: reordered })).body, first.body);
    assert.equal((await itemsOf(player)).length, 2);
  });

  test(`a ${name} key is refused for another request or player`, async () => {
    const { game, player } = await start();
    const other = { ...(await makePlayer({ game })) };
    const key = newKey();
    const body = { gameId: game, items: [coal(5)] };
    await post(path, player, body, key);
    const otherPath = path === importPath ? holdPath : importPath;
    for (const attempt of [post(path, player, { gameId: game, items: [coal(6)] }, key), post(path, other, body, key), post(otherPath, player, body, key)]) {
      const refused = await attempt;
      assert.deepEqual([refused.status, refused.body], [409, "idempotency key already used for another request"]);
    }
    assert.equal((await itemsOf(other)).length, 0);
    assert.equal((await itemsOf(player)).length, 1);
  });

  test(`a ${name} that changed nothing is not remembered`, async () => {
    const { game, player } = await start();
    const key = newKey();
    assert.equal((await post(path, player, { gameId: game, items: [{ nativeItemId: "t:none", quantity: 1 }] }, key)).body.rejected.length, 1);
    assert.equal((await post(path, player, { gameId: game, items: [coal(1)] }, key)).body[list].length, 1);
  });

  test(`a malformed ${name} key is a 400`, async () => {
    const { game, player } = await start();
    for (const key of ["short", "x".repeat(65), "with_underscore_in_it"]) {
      const refused = await post(path, player, { gameId: game, items: [coal(1)] }, { headers: { "Idempotency-Key": key } });
      assert.deepEqual([refused.status, refused.body], [400, "invalid idempotency key"], key);
    }
    assert.equal((await itemsOf(player)).length, 0);
  });

  test(`copies of one keyed ${name} sent together act once`, async () => {
    const { game, player } = await start();
    const key = newKey();
    const answers = await Promise.all(Array.from({ length: 8 }, () => post(path, player, { gameId: game, items: [coal(5)] }, key)));
    for (const answer of answers) assert.deepEqual(answer.body, answers[0].body);
    assert.deepEqual((await itemsOf(player)).map((i) => i.quantity), [5]);
  });
}

test("imports at the same moment never pass the capacity or lose a stack", async () => {
  const { game, player } = await start({ slots: 3 });
  await Promise.all(Array.from({ length: 10 }, (_, i) => doImport(game, player, [i % 2 ? coal(1) : sword()])));
  const rows = await itemsOf(player);
  assert.ok(rows.length <= 3);
  assert.ok(rows.filter((r) => r.subcategory === "Coal").length <= 1);
});
