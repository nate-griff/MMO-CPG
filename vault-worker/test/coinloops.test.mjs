// Crafts and trades that make coins from shop goods (src/coinloops.ts).
import assert from "node:assert/strict";
import { before, test } from "node:test";
import { api, makeAdmin, makePlayer, makeSession } from "./harness.mjs";

const { conversions } = await import("../src/coinloops.ts");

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

test("every item a conversion names is in the Minecraft catalog", async () => {
  const catalog = (await send("GET", "/admin/game-item-mappings/minecraft")).body;
  const known = new Set(catalog.map((row) => row.nativeItemId.replace("minecraft:", "")));
  const named = conversions.minecraft.flatMap((c) => Object.keys({ ...c.from, ...c.to }));
  assert.deepEqual([...new Set(named.filter((item) => !known.has(item)))], []);
});

test("shipped prices allow no crafting loop, and a cheaper emerald closes the trading ones", async (t) => {
  const shipped = (await send("GET", "/admin/shop/minecraft")).body;
  t.after(() => send("PUT", "/admin/shop/minecraft", { body: shipped }));
  const found = await loops();
  // Known and left to the maintainer: villagers pay an emerald, which the shop buys for more.
  assert.deepEqual(found.filter((loop) => !loop.how.startsWith("Trade")), []);
  assert.ok(found.some((loop) => loop.from.rabbit === 4 && loop.paid > loop.cost));

  const cheaper = shipped.map((row) =>
    row.subcategory === "Emerald" ? { ...row, sellPrice: 50 } : row.subcategory === "EmeraldBlock" ? { ...row, sellPrice: 450 } : row,
  );
  assert.equal((await send("PUT", "/admin/shop/minecraft", { body: cheaper })).status, 200);
  assert.deepEqual(await loops(), []);
  assert.deepEqual(await loops("stardew"), []);
});
