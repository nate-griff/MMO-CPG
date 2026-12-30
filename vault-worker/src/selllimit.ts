// How fast one player can sell, across every game: items a minute, items an hour
// and coins an hour, each over the time just past, from the vault's own record of
// sales. An administrator sets the three.
import type { Db } from "./db";
import type { EconomyConfig } from "./economy";
import { HttpError } from "./http";

/** The largest stack either game holds. */
const biggestStack = 999;

/**
 * Throws if selling this much would pass a limit. A stack sold straight from the
 * game has already left the inventory and cannot be split, so it is answered
 * 429, which the mods take as "ask again later", and one that is over a limit
 * all by itself goes through once nothing else counts against that limit.
 */
export function checkSellLimit(db: Db, playerId: string, quantity: number, coins: number, fromGame: boolean): void {
  const config = db.first<EconomyConfig>("SELECT * FROM economy_config WHERE id = 1")!;
  const sold = (seconds: number) =>
    db.first<{ items: number; coins: number }>(
      `SELECT COALESCE(SUM(quantity), 0) AS items, COALESCE(SUM(amount), 0) AS coins FROM wallet_transactions
       WHERE player_id = ? AND created_at > datetime('now', ?) AND reason IN ('shop_sell', 'shop_sell_direct')`,
      playerId,
      `-${seconds} seconds`,
    )!;
  const minute = sold(60);
  const hour = sold(3600);
  const limits = [
    { used: minute.items, more: quantity, limit: config.sell_items_per_minute, what: "items a minute" },
    { used: hour.items, more: quantity, limit: config.sell_items_per_hour, what: "items an hour" },
    { used: hour.coins, more: coins, limit: config.sell_coins_per_hour, what: "coins an hour" },
  ];
  const unsplittable = fromGame && quantity <= biggestStack;
  for (const { used, more, limit, what } of limits) {
    if (used + more <= limit || (unsplittable && used === 0)) continue;
    const advice = !unsplittable && more > limit ? "Sell fewer at once." : "Try again later.";
    throw new HttpError(unsplittable ? 429 : 400, `selling limit reached: ${limit} ${what}. ${advice}`);
  }
}
