// The shared item list: the names every game's catalog and shop point into.
import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { before, test } from "node:test";
import { api, makeAdmin, makeItem, makePlayer, one, sql } from "./harness.mjs";

let admin;
before(async () => {
  admin = (await makeAdmin()).session;
});

const send = (method, path, body) => api(method, path, { admin: true, session: admin, body });
const catalogOf = (game) => `/admin/game-item-mappings/${game}`;
const shopOf = (game) => `/admin/shop/${game}`;
const newGame = () => `game-${randomUUID()}`;
// Letters and digits only, so that a change of case or spacing is the only difference.
const unique = (name) => `${name}${randomUUID().replaceAll("-", "")}`;
const mapping = (subcategory, more = {}) => ({ nativeItemId: `x:${subcategory}`, category: "Material", subcategory, baseTier: 1, ...more });
const listing = (subcategory, more = {}) => ({ category: "Material", subcategory, sellPrice: 1, buyPrice: 2, ...more });

const listed = async (subcategory) =>
  (await sql(["SELECT category, subcategory, material FROM item_types WHERE lower(subcategory) = lower(?) ORDER BY material", subcategory]))[0];

async function saved(path, rows) {
  const response = await send("PUT", path, rows);
  assert.equal(response.status, 200, JSON.stringify(response.body));
}

async function refused(path, rows, text) {
  const response = await send("PUT", path, rows);
  assert.equal(response.status, 400, JSON.stringify(response.body));
  assert.match(response.body, text);
}

test("saving a catalog adds its new names to the shared list, once for every game", async () => {
  const name = unique("Ore");
  await saved(catalogOf(newGame()), [mapping(name), mapping(name, { nativeItemId: "x:iron", material: "Iron" })]);
  await saved(catalogOf(newGame()), [mapping(name, { nativeItemId: "y:ore", baseTier: 7 })]);
  assert.deepEqual(await listed(name), [
    { category: "Material", subcategory: name, material: "" },
    { category: "Material", subcategory: name, material: "Iron" },
  ]);
});

test("a name leaves the list once no catalog, price or vault item uses it", async () => {
  const [game, name] = [newGame(), unique("Ore")];
  await saved(catalogOf(game), [mapping(name)]);
  await saved(shopOf(game), [listing(name)]);
  await saved(catalogOf(game), []);
  assert.equal((await listed(name)).length, 1, "the price still uses it");
  await saved(shopOf(game), []);
  assert.deepEqual(await listed(name), []);
});

test("a name a vault item still has stays in the list", async () => {
  const [game, name] = [newGame(), unique("Ore")];
  await saved(catalogOf(game), [mapping(name)]);
  await makeItem(await makePlayer({ game }), { game, category: "Material", subcategory: name, material: null });
  await saved(catalogOf(game), []);
  assert.equal((await listed(name)).length, 1);
  await refused(catalogOf(game), [mapping(name.toUpperCase())], /is in the shared list as/);
});

test("a catalog cannot spell a shared name another way, or move it to another category", async () => {
  const [mine, theirs, name] = [newGame(), newGame(), unique("OakLog")];
  const material = unique("Oak");
  await saved(catalogOf(theirs), [mapping(name, { material })]);
  await saved(catalogOf(mine), [mapping(unique("Kept"))]);
  const before = (await send("GET", catalogOf(mine))).body;
  for (const row of [
    mapping(name.toLowerCase()),
    mapping(name.replace("OakLog", "Oak Log")),
    mapping(name, { category: "Tool" }),
    mapping(name, { material: material.toLowerCase() }),
    mapping(unique("Other"), { material: material.toUpperCase() }),
    mapping(unique("Other"), { category: "material" }),
  ]) {
    await refused(catalogOf(mine), [mapping(unique("Fine")), row], /is in the shared list as/);
  }
  assert.deepEqual((await send("GET", catalogOf(mine))).body, before);
});

test("a game may rename a name that nothing else uses", async () => {
  const [game, name] = [newGame(), unique("Ore")];
  await saved(catalogOf(game), [mapping(name)]);
  await saved(catalogOf(game), [mapping(name.toUpperCase())]);
  assert.deepEqual(await listed(name), [{ category: "Material", subcategory: name.toUpperCase(), material: "" }]);
});

test("a price has to use the shared list's category and spelling", async () => {
  const [mine, theirs, name] = [newGame(), newGame(), unique("Ore")];
  await saved(catalogOf(theirs), [mapping(name, { material: "Iron" })]);
  await refused(shopOf(mine), [listing(name, { category: "Tool" })], /is in the shared list as/);
  await refused(shopOf(mine), [listing(name.toLowerCase())], /is in the shared list as/);
  await saved(shopOf(mine), [listing(name)]);
  assert.equal((await listed(name)).length, 1, "a price for a name in the list adds nothing");

  const fresh = unique("Gem");
  await saved(shopOf(mine), [listing(name), listing(fresh)]);
  assert.deepEqual(await listed(fresh), [{ category: "Material", subcategory: fresh, material: "" }]);
});

// A vault upgraded with names that disagree keeps them, and can still be edited.
test("names a game already uses can be saved again, whatever the list says", async () => {
  const [game, name] = [newGame(), unique("Ore")];
  await saved(catalogOf(newGame()), [mapping(name)]);
  await sql(
    ["INSERT INTO item_types (category, subcategory) VALUES ('Tool', ?)", name],
    ["INSERT INTO game_item_mappings (id, game_id, native_item_id, category, subcategory, base_tier) VALUES (?, ?, 'x:old', 'Tool', ?, 1)", randomUUID(), game, name],
    ["INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price) VALUES (?, ?, 'Tool', ?, 1, 2)", randomUUID(), game, name],
  );
  await saved(catalogOf(game), [mapping(name, { nativeItemId: "x:old", category: "Tool", baseTier: 3 })]);
  await saved(shopOf(game), [listing(name, { category: "Tool", buyPrice: 5 })]);
  assert.equal((await one("SELECT COUNT(*) AS n FROM item_types WHERE subcategory = ?", name)).n, 2);
});
