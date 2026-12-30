// How fast one player can sell (src/selllimit.ts).
import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { before, test } from "node:test";
import { api, makeAdmin, makePlayer, makeSession, one, sql } from "./harness.mjs";
import { makeGame } from "./seed-game.mjs";

let admin;
before(async () => {
  admin = (await makeAdmin()).session;
});

const send = (method, path, options = {}) => api(method, path, { admin: true, session: admin, ...options });

/** A shop that pays `price` for coal, and limits small enough to reach. */
async function setup(t, { price = 10, perMinute = 20, perHour = 50, coins = 1000 } = {}) {
  const game = await makeGame();
  await sql(["UPDATE shop_listings SET sell_price = ?, buy_price = ? WHERE game_id = ? AND subcategory = 'Coal'", price, price + 1, game]);
  const limits = () => one("SELECT sell_items_per_minute a, sell_items_per_hour b, sell_coins_per_hour c FROM economy_config");
  const was = await limits();
  const set = (a, b, c) => sql(["UPDATE economy_config SET sell_items_per_minute = ?, sell_items_per_hour = ?, sell_coins_per_hour = ?", a, b, c]);
  await set(perMinute, perHour, coins);
  t.after(() => set(was.a, was.b, was.c));
  const player = await makePlayer({ game });
  const direct = (quantity, key) =>
    api("POST", `/api/shop/${game}/sell-direct`, {
      token: player.token,
      body: { nativeItemId: "t:coal", quantity },
      headers: key ? { "Idempotency-Key": key } : {},
    });
  /** Makes every sale so far this much older. */
  const age = (seconds) =>
    sql(["UPDATE wallet_transactions SET created_at = datetime(created_at, ?) WHERE player_id = ?", `-${seconds} seconds`, player.id]);
  return { game, player, direct, age };
}

const limited = (answer, status, words) => {
  assert.equal(answer.status, status, JSON.stringify(answer.body));
  assert.match(String(answer.body.error ?? answer.body), words);
};

test("items a minute, then items an hour", async (t) => {
  const { direct, age } = await setup(t);
  assert.equal((await direct(20)).status, 200);
  limited(await direct(1), 429, /20 items a minute/);
  await age(61);
  assert.equal((await direct(20)).status, 200);
  await age(61);
  limited(await direct(11), 429, /50 items an hour/);
  assert.equal((await direct(10)).status, 200);
  await age(3600);
  assert.equal((await direct(20)).status, 200);
});

test("coins an hour, and a refused sale pays nothing", async (t) => {
  const { player, direct, age } = await setup(t, { price: 100 });
  assert.equal((await direct(8)).status, 200);
  limited(await direct(3), 429, /1000 coins an hour/);
  assert.equal((await one("SELECT balance FROM wallets WHERE player_id = ?", player.id)).balance, 800);
  assert.equal((await direct(2)).status, 200);
  await age(3601);
  assert.equal((await direct(3)).status, 200);
});

test("a stack over a limit by itself still sells from the game, when nothing else counts", async (t) => {
  const { direct, age } = await setup(t, { price: 100 });
  assert.equal((await direct(64)).status, 200);
  limited(await direct(1), 429, /selling limit/);
  await age(3601);
  assert.equal((await direct(1)).status, 200);
  limited(await direct(64), 429, /Try again later/);
  limited(await direct(1000), 400, /Sell fewer/);
});

test("a repeated request key is answered, not counted again", async (t) => {
  const { direct } = await setup(t);
  const key = randomUUID();
  assert.equal((await direct(20, key)).status, 200);
  assert.equal((await direct(20, key)).status, 200);
});

test("selling from the vault counts too, and refuses more than a limit at once", async (t) => {
  const { game, player } = await setup(t, { price: 100 });
  const session = await makeSession(player.id);
  const sell = (quantity) =>
    api("POST", `/api/shop/${game}/sell`, { session, body: { subcategory: "Coal", quantity } });
  await sql([
    `INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, quantity, origin_game, origin_item_id)
     VALUES (?, ?, 'Material', 'Coal', 1, 30, ?, 't:coal')`,
    randomUUID(),
    player.id,
    game,
  ]);
  limited(await sell(11), 400, /Sell fewer at once/);
  assert.equal((await sell(10)).status, 200);
  limited(await sell(1), 400, /Try again later/);
  assert.equal((await one("SELECT quantity FROM canonical_items WHERE owner_id = ?", player.id)).quantity, 20);
});

test("neither the coin limit nor a price can be set so that an item cannot be sold", async (t) => {
  const { game } = await setup(t);
  const config = (await send("GET", "/admin/economy-config")).body;
  const dearest = (await one("SELECT MAX(sell_price) m FROM shop_listings")).m;
  const low = await send("PUT", "/admin/economy-config", { body: { ...config, sellCoinsPerHour: dearest - 1 } });
  limited(low, 400, /could not be sold/);
  assert.equal((await send("PUT", "/admin/economy-config", { body: { ...config, sellCoinsPerHour: dearest } })).status, 200);

  // A name no other game prices, so that only the limit stands in the way.
  const gem = { category: "Material", subcategory: `Gem${Date.now()}`, sellPrice: dearest + 1, buyPrice: dearest + 2 };
  const dear = [gem];
  limited(await send("PUT", `/admin/shop/${game}`, { body: dear }), 400, /could not be sold/);
});
