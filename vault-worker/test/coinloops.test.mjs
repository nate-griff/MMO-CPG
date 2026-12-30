// Crafts and trades that make coins from shop goods (src/coinloops.ts).
import assert from "node:assert/strict";
import { before, test } from "node:test";
import { api, makeAdmin, makePlayer, makeSession } from "./harness.mjs";

const { coinLoops, conversions } = await import("../src/coinloops.ts");

let admin;
before(async () => {
  admin = (await makeAdmin()).session;
});

const send = (method, path, options = {}) => api(method, path, { admin: true, session: admin, ...options });
const loops = async (game = "minecraft") => (await send("GET", `/admin/shop/${game}/loops`)).body.loops;

test("only an administrator may check", async () => {
  const session = await makeSession((await makePlayer()).id);
  assert.equal((await api("GET", "/admin/shop/minecraft/loops", { admin: true })).status, 401);
  assert.equal((await api("GET", "/admin/shop/minecraft/loops", { admin: true, session })).status, 403);
});

test("every item a conversion takes or makes is in the catalog, or another conversion uses it", async () => {
  const catalog = (await send("GET", "/admin/game-item-mappings/minecraft")).body;
  const known = new Set(catalog.map((row) => row.nativeItemId.replace("minecraft:", "")));
  const taken = new Set(conversions.minecraft.flatMap((c) => Object.keys(c.from)));
  const made = new Set(conversions.minecraft.flatMap((c) => Object.keys(c.to)));
  assert.deepEqual([...taken].filter((item) => !known.has(item) && !made.has(item)), []);
  assert.deepEqual([...made].filter((item) => !known.has(item) && !taken.has(item)), []);
});

/** A shop that sells and buys only these, as [sell, buy]. */
const shop = (prices) => (item) => (prices[item] ? { sell: prices[item][0], buy: prices[item][1] } : undefined);

test("a chain of steps is followed through goods the shop does not list", () => {
  // Sand to glass to panes to an emerald: eleven panes are 4.125 sand.
  assert.deepEqual(coinLoops("minecraft", shop({ sand: [2, 6], emerald: [31, 660] })), [
    {
      how: "Smelt glass, then Craft glass panes, then Trade to a cartographer",
      from: { sand: 66 },
      to: { emerald: 16 },
      villager: true,
      cost: 396,
      paid: 496,
    },
  ]);
  // A villager trade is work in the game, so a quarter over the cost is allowed.
  assert.deepEqual(coinLoops("minecraft", shop({ sand: [2, 6], emerald: [30, 660] })), []);
});

test("crafting alone may not make coins at all", () => {
  const found = coinLoops("minecraft", shop({ wheat: [13, 62], bread: [187, 200] }));
  assert.deepEqual(found.map((loop) => [loop.how, loop.cost, loop.paid, loop.villager]), [["Craft bread", 186, 187, false]]);
});

test("goods a villager sells for a traded emerald count too", () => {
  const found = coinLoops("minecraft", shop({ rabbit: [6, 14], quartz_block: [80, 897] }));
  assert.deepEqual(found, [
    {
      how: "Trade to a butcher, then Trade emeralds with a mason",
      from: { rabbit: 4 },
      to: { quartz_block: 1 },
      villager: true,
      cost: 56,
      paid: 80,
    },
  ]);
});

test("what a traded block drops when broken counts too", () => {
  // Two emeralds buy a fisherman's campfire, which breaks into two charcoal.
  const found = coinLoops("minecraft", shop({ rabbit: [6, 14], charcoal: [71, 92] }));
  assert.deepEqual(found.map((loop) => [loop.how, loop.from, loop.to, loop.cost, loop.paid]), [
    ["Trade to a butcher, then Trade emeralds with a fisherman, then Break a campfire", { rabbit: 8 }, { charcoal: 2 }, 112, 142],
  ]);
});

test("a later, cheaper way replaces an earlier one", () => {
  // Nine emeralds from rabbits make a block that sells for more than they cost.
  const found = coinLoops("minecraft", shop({ rabbit: [6, 14], emerald: [55, 660], emerald_block: [1821, 7288] }));
  assert.deepEqual(found.map((loop) => [loop.from, loop.to, loop.cost, loop.paid]), [[{ rabbit: 36 }, { emerald_block: 1 }, 504, 1821]]);
});

test("shipped prices break neither rule, and the route checks the saved ones", async (t) => {
  const shipped = (await send("GET", "/admin/shop/minecraft")).body;
  t.after(() => send("PUT", "/admin/shop/minecraft", { body: shipped }));
  assert.deepEqual(await loops(), []);
  assert.deepEqual(await loops("stardew"), []);

  const dear = shipped.map((row) => (row.subcategory === "Emerald" ? { ...row, sellPrice: 600 } : row));
  assert.equal((await send("PUT", "/admin/shop/minecraft", { body: dear })).status, 200);
  assert.ok((await loops()).some((loop) => loop.to.emerald && loop.paid > loop.cost));
});
