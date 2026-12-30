// The /admin routes, except the Players tab (players.test.mjs).
import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { before, test } from "node:test";
import { api, approve, itemRow, makeAdmin, makeItem, makePlayer, makeServer, makeSession, one } from "./harness.mjs";

let admin;
before(async () => {
  admin = (await makeAdmin()).session;
});

const send = (method, path, options = {}) => api(method, path, { admin: true, session: admin, ...options });
const newGame = () => `game-${randomUUID()}`;
const unique = (name) => `${name}-${randomUUID()}`;
const etagOf = async (path) => (await send("GET", path)).headers.get("etag");
const save = (path, body, ifMatch) => send("PUT", path, { body, headers: ifMatch ? { "If-Match": ifMatch } : {} });

function expect(response, status, body) {
  assert.equal(response.status, status, JSON.stringify(response.body));
  if (body !== undefined) assert.deepEqual(response.body, body);
}

const mapping = (name, more = {}) => ({ nativeItemId: `x:${name}`, category: "Material", subcategory: name, baseTier: 1, ...more });
const listing = (name, more = {}) => ({ category: "Material", subcategory: name, sellPrice: 1, buyPrice: 2, ...more });

const allRoutes = [
  ["GET", "/admin/economy-config"],
  ["PUT", "/admin/economy-config"],
  ["GET", "/admin/game-item-mappings/minecraft"],
  ["PUT", "/admin/game-item-mappings/minecraft"],
  ["GET", "/admin/shop/minecraft"],
  ["PUT", "/admin/shop/minecraft"],
  ["GET", "/admin/locked-items"],
  ["POST", "/admin/locked-items/x/resolve"],
  ["GET", "/admin/servers"],
  ["POST", "/admin/servers"],
  ["POST", "/admin/servers/x/rotate"],
  ["POST", "/admin/servers/x/revoke"],
  ["GET", "/admin/mods/stardew"],
  ["POST", "/admin/mods/stardew/DLX.QuickSave/unblock"],
  ["POST", "/admin/mods/stardew/DLX.QuickSave/block"],
];

test("every admin route refuses a visitor and a player who is no administrator", async () => {
  const player = await makePlayer();
  const session = await makeSession(player.id);
  for (const [method, path] of allRoutes) {
    expect(await api(method, path, { admin: true }), 401, "unauthorized");
    expect(await api(method, path, { admin: true, token: player.token }), 401, "unauthorized");
    expect(await api(method, path, { admin: true, session }), 403, "forbidden");
  }
});

test("the player host does not serve the admin routes", async () => {
  const response = await api("GET", "/admin/servers", { session: admin });
  assert.ok(!(response.headers.get("content-type") ?? "").startsWith("application/json"));
  const name = unique("nope");
  await api("POST", "/admin/servers", { session: admin, body: { name, gameId: "minecraft" } });
  assert.equal(await one("SELECT id FROM game_servers WHERE name = ?", name), undefined);
});

test("a wrong method on an admin route is 405", async () => {
  expect(await send("DELETE", "/admin/economy-config"), 405);
  expect(await send("GET", "/admin/servers/x/rotate"), 405);
});

const configPath = "/admin/economy-config";
const limits = { sellItemsPerMinute: 2000, sellItemsPerHour: 10000, sellCoinsPerHour: 500000 };
const config = (bandBaseCost) => ({ startingSlots: 10, slotsPerBand: 2, bandBaseCost, bandGrowthPercent: 10, maxSlots: 500, ...limits });

test("economy config: read, save and stale copies", async (t) => {
  const original = await send("GET", configPath);
  t.after(() => save(configPath, original.body));
  expect(original, 200);
  assert.deepEqual(Object.keys(original.body), ["startingSlots", "slotsPerBand", "bandBaseCost", "bandGrowthPercent", "maxSlots", ...Object.keys(limits)]);
  const loaded = original.headers.get("etag");
  assert.match(loaded, /^"[0-9a-f]{64}"$/);

  const first = await save(configPath, config(30), loaded);
  expect(first, 200, config(30));
  const saved = first.headers.get("etag");
  assert.notEqual(saved, loaded);
  assert.equal(await etagOf(configPath), saved);

  expect(
    await save(configPath, config(40), loaded),
    409,
    "The economy config was changed after you loaded it, so nothing was saved. Reload it and make your changes again.",
  );
  assert.equal((await send("GET", configPath)).body.bandBaseCost, 30);
  expect(await save(configPath, config(40), saved), 200, config(40));
  expect(await save(configPath, config(50)), 200, config(50));
});

test("economy config: refused values change nothing", async () => {
  const before = await etagOf(configPath);
  const bad = [
    { startingSlots: 0 }, { slotsPerBand: 0 }, { bandBaseCost: 0 }, { bandGrowthPercent: -1 }, { maxSlots: 9 }, { maxSlots: null },
    { sellItemsPerMinute: 0 }, { sellItemsPerHour: 1999 }, { sellCoinsPerHour: 0 },
  ];
  for (const change of bad) {
    expect(await save(configPath, { ...config(30), ...change }), 400, "invalid economy config values");
  }
  expect(await send("PUT", configPath, { raw: "null" }), 400, "invalid economy config values");
  for (const raw of ["", "{", "[]", '"x"', JSON.stringify({ ...config(30), maxSlots: "500" }), JSON.stringify({ ...config(30), maxSlots: 500.5 })]) {
    expect(await send("PUT", configPath, { raw }), 400, "invalid request body");
  }
  assert.equal(await etagOf(configPath), before);
});

const replaceable = [
  {
    name: "catalog",
    path: (game) => `/admin/game-item-mappings/${game}`,
    row: mapping,
    stale: "The item catalog was changed after you loaded it, so nothing was saved. Reload it and make your changes again.",
  },
  {
    name: "shop",
    path: (game) => `/admin/shop/${game}`,
    row: listing,
    stale: "The shop listings were changed after you loaded them, so nothing was saved. Reload them and make your changes again.",
  },
];

for (const { name, path, row, stale } of replaceable) {
  test(`${name}: the seeded rows are listed in order with an ETag`, async () => {
    const response = await send("GET", path("minecraft"));
    expect(response, 200);
    assert.ok(response.body.length > 10);
    assert.match(response.headers.get("etag"), /^"[0-9a-f]{64}"$/);
    expect(await send("GET", path(newGame())), 200, []);
  });

  test(`${name}: a save replaces every row, and a stale copy is refused`, async () => {
    const at = path(newGame());
    const [zinc, amber, second] = [unique("Zinc"), unique("Amber"), unique("Second")];
    const loaded = await etagOf(at);
    const first = await save(at, [row(zinc), row(amber)], loaded);
    expect(first, 200, "");
    const saved = first.headers.get("etag");
    assert.notEqual(saved, loaded);
    const listed = await send("GET", at);
    assert.equal(listed.headers.get("etag"), saved);
    assert.deepEqual(listed.body, [row(amber), row(zinc)]);

    expect(await save(at, [row(second)], loaded), 409, stale);
    assert.deepEqual((await send("GET", at)).body, [row(amber), row(zinc)]);
    expect(await save(at, [row(second)], saved), 200);
    expect(await send("GET", at), 200, [row(second)]);
    expect(await save(at, []), 200);
    expect(await send("GET", at), 200, []);
  });

  test(`${name}: the forms of If-Match`, async () => {
    const at = path(newGame());
    const forms = [
      [() => undefined, 200], [() => "*", 200], [(etag) => `W/${etag}`, 200], [(etag) => `"other", ${etag}`, 200], [() => '"other"', 409],
    ];
    for (const [form, status] of forms) {
      expect(await save(at, [row(unique("Custom"))], form(await etagOf(at))), status);
    }
  });

  test(`${name}: bodies that are no list of rows`, async () => {
    const at = path(newGame());
    await save(at, [row(unique("Kept"))]);
    const before = await etagOf(at);
    expect(await send("PUT", at, { raw: "null" }), 400, "request body must be a list");
    for (const raw of ["", "{}", "[1]", '["x"]', "[", JSON.stringify([{ ...row("a"), category: 5 }])]) {
      expect(await send("PUT", at, { raw }), 400, "invalid request body");
    }
    // A wrong type anywhere is reported before an unusable row.
    expect(await save(at, [row(""), { ...row("b"), category: 5 }]), 400, "invalid request body");
    assert.equal(await etagOf(at), before);
  });
}

test("catalog: optional fields are kept, and left out when empty", async () => {
  const at = `/admin/game-item-mappings/${newGame()}`;
  const full = mapping("A", { material: "Iron", element: "Fire", maxDurability: 250 });
  expect(await save(at, [full, mapping("B", { material: "", element: null, maxDurability: 0, extra: 1 })]), 200);
  expect(await send("GET", at), 200, [full, mapping("B", { maxDurability: 0 })]);
});

test("catalog: unusable rows change nothing", async () => {
  const at = `/admin/game-item-mappings/${newGame()}`;
  await save(at, [mapping("Kept")]);
  const required = "nativeItemId, category and subcategory are required for every mapping";
  const tier = "baseTier must be between 1 and 10 for every mapping";
  const cases = [
    [[mapping("A", { nativeItemId: " " })], required],
    [[mapping("A", { category: "" })], required],
    [[mapping("")], required],
    [[null], required],
    [[mapping("One"), mapping("Two", { nativeItemId: "x:One" })], 'nativeItemId "x:One" appears more than once'],
    [[mapping("One"), mapping("One", { nativeItemId: "x:b" })], '"x:b" has the same category, subcategory and material as another mapping'],
    [[mapping("A", { baseTier: 0 })], tier],
    [[mapping("A", { baseTier: -1 })], tier],
    [[mapping("A", { baseTier: 11 })], tier],
    [[mapping("A", { baseTier: undefined })], tier],
  ];
  for (const [body, message] of cases) expect(await save(at, body), 400, message);
  expect(await send("GET", at), 200, [mapping("Kept")]);
  expect(await save(at, [mapping("Low"), mapping("High", { baseTier: 10 }), mapping("High", { nativeItemId: "x:h2", material: "Iron" })]), 200);
});

test("shop: unusable rows change nothing", async () => {
  const at = `/admin/shop/${newGame()}`;
  const kept = listing(unique("Kept"));
  await save(at, [kept]);
  const name = unique("A");
  const required = "category and subcategory are required for every listing";
  const negative = "sellPrice and buyPrice must be non-negative for every listing";
  const order = "buyPrice must exceed sellPrice for every listing";
  const cases = [
    [[listing(" ")], required],
    [[listing(name, { category: "" })], required],
    [[null], required],
    [[listing(name), listing(name)], `subcategory "${name}" appears more than once`],
    [[listing(name, { sellPrice: -1000000, buyPrice: -999999 })], negative],
    [[listing(name, { sellPrice: -5, buyPrice: 10 })], negative],
    [[listing(name, { sellPrice: 5, buyPrice: -1 })], negative],
    [[listing(name, { sellPrice: 5, buyPrice: 5 })], order],
    [[listing(name, { sellPrice: undefined, buyPrice: undefined })], order],
  ];
  for (const [body, message] of cases) expect(await save(at, body), 400, message);
  expect(await send("GET", at), 200, [kept]);
});

test("shop: prices must hold up against other games", async () => {
  const [mine, theirs] = [newGame(), newGame()];
  const name = unique("Shared");
  expect(await save(`/admin/shop/${theirs}`, [listing(name, { sellPrice: 10, buyPrice: 20 })]), 200);
  const at = `/admin/shop/${mine}`;
  const price = (sellPrice, buyPrice) => save(at, [listing(name, { sellPrice, buyPrice })]);
  expect(await price(1, 10), 400, `subcategory "${name}": buyPrice must exceed 10, which ${theirs} pays for it`);
  expect(await price(20, 30), 400, `subcategory "${name}": sellPrice must be below 20, which ${theirs} charges for it`);
  expect(await send("GET", at), 200, []);
  expect(await price(19, 21), 200);
  // Its own old prices do not count against it.
  expect(await price(1, 11), 200);
});

test("locked items: only locked ones are listed", async () => {
  const player = await makePlayer();
  const coal = { category: "Material", subcategory: "Coal", quantity: 10 };
  const locked = await makeItem(player, { ...coal, material: null, vaultState: "Locked" });
  const iron = await makeItem(player, { ...coal, vaultState: "Locked" });
  await makeItem(player, coal);
  const response = await send("GET", "/admin/locked-items");
  expect(response, 200);
  const mine = response.body.filter((item) => item.ownerId === player.id).sort((a, b) => ("material" in a) - ("material" in b));
  const common = { ownerId: player.id, ownerUsername: player.id, category: "Material", subcategory: "Coal" };
  assert.deepEqual(mine, [
    { id: locked, ...common, quantity: 10, originGame: "minecraft" },
    { id: iron, ...common, material: "Iron", quantity: 10, originGame: "minecraft" },
  ]);
});

const resolve = (id, body) => send("POST", `/admin/locked-items/${id}/resolve`, { body });

test("locked items: a decision applies once", async () => {
  const player = await makePlayer();
  for (const [action, state] of [["return", "Stored"], ["discard", "Consumed"]]) {
    const id = await makeItem(player, { quantity: 10, vaultState: "Locked" });
    await one("UPDATE canonical_items SET checked_out_to_game_id = 'minecraft', checked_out_to_session_id = 's-1' WHERE id = ?", id);
    const listed = (await send("GET", "/admin/locked-items")).body.find((item) => item.id === id);
    assert.equal(listed.sessionId, "s-1");
    expect(await resolve(id, { action }), 200, "");
    const row = await itemRow(id);
    assert.deepEqual(
      [row.vault_state, row.quantity, row.checked_out_to_game_id, row.checked_out_to_session_id],
      [state, 10, null, null],
    );
    for (const again of ["return", "discard"]) expect(await resolve(id, { action: again }), 409, "item is no longer locked");
    assert.equal((await itemRow(id)).vault_state, state);
  }
});

test("locked items: returning an empty one consumes it", async () => {
  const id = await makeItem(await makePlayer(), { quantity: 0, vaultState: "Locked" });
  expect(await resolve(id, { action: "return" }), 200);
  assert.equal((await itemRow(id)).vault_state, "Consumed");
});

test("locked items: an item a game asked to hold can be returned", async () => {
  const player = await makePlayer();
  const body = { gameId: "minecraft", items: [{ nativeItemId: "minecraft:coal", quantity: 5 }] };
  const { id } = (await api("POST", "/api/players/me/items/import/hold", { token: player.token, body })).body.held[0];
  const listed = (await send("GET", "/admin/locked-items")).body.find((item) => item.id === id);
  assert.ok(listed && !("sessionId" in listed));
  expect(await resolve(id, { action: "return" }), 200);
  const row = await itemRow(id);
  assert.deepEqual([row.vault_state, row.quantity, row.checked_out_to_game_id], ["Stored", 5, null]);
});

test("locked items: refused requests", async () => {
  const player = await makePlayer();
  const locked = await makeItem(player, { vaultState: "Locked" });
  const stored = await makeItem(player);
  const wrong = 'action must be "return" or "discard"';
  expect(await resolve(locked, { action: "unlock" }), 400, wrong);
  expect(await resolve(locked, {}), 400, wrong);
  expect(await resolve(locked, "return"), 400, "invalid request body");
  expect(await resolve("no-such-item", { action: "return" }), 404, "item not found");
  expect(await resolve(stored, { action: "discard" }), 409, "item is no longer locked");
  assert.equal((await itemRow(locked)).vault_state, "Locked");
  assert.equal((await itemRow(stored)).vault_state, "Stored");
});

// A server that may act gets past sign-in to the 404 for an unknown route.
const serverStatus = async (server, player) => (await api("GET", "/api/nothing", { server: { ...server, player: player.id } })).status;

test("servers: add, list, change the secret and revoke", async () => {
  const name = unique("My server").slice(0, 40);
  const added = await send("POST", "/admin/servers", { body: { name: `  ${name} `, gameId: " minecraft " } });
  expect(added, 200);
  assert.equal(added.headers.get("cache-control"), "no-store");
  assert.deepEqual(Object.keys(added.body).sort(), ["id", "secret"]);
  const { id, secret } = added.body;
  assert.match(secret, /^[0-9a-f]{64}$/);
  const find = async () => (await send("GET", "/admin/servers")).body.find((server) => server.id === id);

  const fresh = await find();
  assert.deepEqual(Object.keys(fresh).sort(), ["createdAt", "gameId", "id", "name"]);
  assert.equal(fresh.name, name);
  assert.equal(fresh.gameId, "minecraft");
  assert.match(fresh.createdAt, /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$/);

  const player = await makePlayer();
  await approve({ id }, player);
  assert.equal(await serverStatus({ secret }, player), 404);
  assert.match((await find()).lastUsedAt, /Z$/);

  const rotated = await send("POST", `/admin/servers/${id}/rotate`);
  expect(rotated, 200);
  assert.equal(rotated.headers.get("cache-control"), "no-store");
  assert.equal(rotated.body.id, id);
  assert.equal(await serverStatus({ secret }, player), 401);
  assert.equal(await serverStatus({ secret: rotated.body.secret }, player), 404);

  expect(await send("POST", `/admin/servers/${id}/revoke`), 200, "");
  assert.equal(await serverStatus({ secret: rotated.body.secret }, player), 401);
  assert.match((await find()).revokedAt, /Z$/);
  assert.notEqual((await one("SELECT revoked_at FROM server_grants WHERE server_id = ?", id)).revoked_at, null);
  for (const step of ["rotate", "revoke"]) expect(await send("POST", `/admin/servers/${id}/${step}`), 404, "server not found or revoked");
  expect(await send("POST", "/admin/servers/none/revoke"), 404, "server not found or revoked");
});

test("servers: revoking one leaves the others", async () => {
  const [gone, kept] = [await makeServer(), await makeServer()];
  const player = await makePlayer();
  for (const server of [gone, kept]) await approve(server, player);
  expect(await send("POST", `/admin/servers/${gone.id}/revoke`), 200);
  assert.equal(await serverStatus(gone, player), 401);
  assert.equal(await serverStatus(kept, player), 404);
});

test("servers: names and games that are refused", async () => {
  const badName = "a server needs a name of at most 64 printable characters";
  const badGame = "a server needs a game id of at most 64 characters";
  const add = (name, gameId = "minecraft") => send("POST", "/admin/servers", { body: { name, gameId } });
  for (const name of [undefined, "", "  ", "x".repeat(65), "a\u0007b", "a\u202eb", "a\u200bb", "a\u00a0b", "a\nb"]) expect(await add(name), 400, badName);
  for (const game of [null, " ", "g".repeat(65), "é".repeat(33)]) expect(await add("ok", game), 400, badGame);
  for (const raw of ["", "[]", '{"name":1}']) expect(await send("POST", "/admin/servers", { raw }), 400, "invalid request body");
  for (const name of ["x".repeat(64), "😀".repeat(64), "Café 東京 №1"]) expect(await add(name), 200);
});

test("mods: unblock and block, whatever the case of the id", async () => {
  const listed = await send("GET", "/admin/mods/stardew");
  expect(listed, 200);
  assert.deepEqual(listed.body.map((mod) => mod.id), [
    "DLX.QuickSave",
    "tbonehunter.QuickSaveAutomated",
    "NoobSama101.MultiSaveCheckpoint",
    "NoobSama101.MultiSaveCheckpointQuickSaveEdition",
    "Omegasis.SaveAnywhere",
  ]);
  assert.deepEqual(listed.body[0], {
    id: "DLX.QuickSave",
    name: "Quick Save",
    reason: "Saves during the day on a key press, and can load that save again.",
    blocked: true,
  });
  const blocked = async () => (await send("GET", "/admin/mods/stardew")).body.filter((mod) => mod.blocked).length;
  assert.equal(await blocked(), 5);
  for (const id of ["DLX.QuickSave", "dlx.quicksave"]) expect(await send("POST", `/admin/mods/stardew/${id}/unblock`), 200, "");
  assert.equal(await blocked(), 4);
  expect(await send("POST", "/admin/mods/stardew/DLX.QUICKSAVE/block"), 200, "");
  assert.equal(await blocked(), 5);
  expect(await send("GET", "/admin/mods/minecraft"), 200, []);
  for (const path of ["stardew/some.OtherMod", "minecraft/DLX.QuickSave"]) {
    expect(await send("POST", `/admin/mods/${path}/unblock`), 404, "that mod is not on the list");
  }
});
