// A game of its own for one test, so that tests share no catalog or prices.
import { randomUUID } from "node:crypto";
import { api, approve, makePlayer, makeServer, sql } from "./harness.mjs";

const items = [
  // native id, category, subcategory, base tier, material, max durability
  ["t:sword", "Weapon", "Sword", 4, "Iron", 250],
  ["t:coal", "Material", "Coal", 2, null, null],
  ["t:stone", "BuildingBlock", "Stone", 1, null, null],
];
const prices = [
  // category, subcategory, sell price, buy price. The catalog has no Ghost.
  ["Material", "Coal", 35, 72],
  ["Material", "Ghost", 1, 3],
];

export async function makeGame() {
  const game = `g-${randomUUID()}`;
  await sql(
    ...items.map(([, category, subcategory, , material]) => [
      "INSERT OR IGNORE INTO item_types (category, subcategory, material) VALUES (?, ?, ?)",
      category,
      subcategory,
      material ?? "",
    ]),
    ...items.map((item) => [
      `INSERT INTO game_item_mappings (id, game_id, native_item_id, category, subcategory, base_tier, material, max_durability)
       VALUES (?, ?, ?, ?, ?, ?, COALESCE(?, ''), ?)`,
      randomUUID(),
      game,
      ...item,
    ]),
    ...prices.map((price) => [
      "INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price) VALUES (?, ?, ?, ?, ?, ?)",
      randomUUID(),
      game,
      ...price,
    ]),
  );
  return game;
}

/** A new game and a player linked to it. */
export async function start(options = {}) {
  const game = await makeGame();
  return { game, player: await makePlayer({ ...options, game }) };
}

export async function makeApprovedServer(game, player) {
  const server = await makeServer(game);
  await approve(server, player);
  return { ...server, player: player.id };
}

export const itemsOf = async (player) =>
  (await sql(["SELECT * FROM canonical_items WHERE owner_id = ? ORDER BY created_at, rowid", player.id]))[0];

export const ledgerOf = async (player) =>
  (await sql(["SELECT amount, balance_after, reason, vouched_by FROM wallet_transactions WHERE player_id = ? ORDER BY rowid", player.id]))[0];

export const post = (path, player, body, options = {}) => api("POST", path, { token: player.token, body, ...options });

export const newKey = () => ({ headers: { "Idempotency-Key": randomUUID() } });

/** Close to the largest whole number the vault can hold, 2^53 - 1. */
export const nearMax = "9007199254740985";
