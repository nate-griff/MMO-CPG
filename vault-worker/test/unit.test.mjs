// Rules that are easier to check without a vault: the arithmetic, and which
// writes count as cross-site.
import assert from "node:assert/strict";
import { test } from "node:test";
import { bandCost, computeTier, nextBandCost, safeAdd, safeMultiply } from "../src/economy.ts";
import { adminIds, missingSettings } from "../src/env.ts";
import { crossOriginAllowed } from "../src/origin.ts";

const max = Number.MAX_SAFE_INTEGER;
const config = { starting_slots: 25, slots_per_band: 5, band_base_cost: 50, band_growth_percent: 15, max_slots: 1000 };

test("each band of slots costs 15% more", () => {
  const costs = Array.from({ length: 10 }, (_, i) => bandCost(config, i + 1));
  assert.deepEqual(costs, [50, 57, 66, 76, 87, 101, 116, 133, 153, 176]);
});

test("a band's cost stops at the largest safe number", () => {
  assert.equal(bandCost(config, 10_000), max);
  const doubling = { ...config, band_base_cost: 1, band_growth_percent: 100 };
  assert.equal(bandCost(doubling, 53), 2 ** 52);
  assert.equal(bandCost(doubling, 54), max);
});

test("the next band follows from the slots owned", () => {
  assert.deepEqual(nextBandCost(config, 25), { cost: 50, atMax: false });
  assert.deepEqual(nextBandCost(config, 30), { cost: 57, atMax: false });
  // Starting slots raised above what this player has: the first band, not a discount.
  assert.deepEqual(nextBandCost({ ...config, starting_slots: 100 }, 25), { cost: 50, atMax: false });
  for (const slots of [1000, 1005]) assert.equal(nextBandCost(config, slots).atMax, true);
});

test("sums and products that lose precision are refused", () => {
  assert.equal(safeMultiply(7, 5), 35);
  assert.equal(safeMultiply(0, max), 0);
  assert.equal(safeMultiply(-3, 4), -12);
  for (const [a, b] of [[7, 1.4e18], [max, 2], [-max, 2], [2 ** 27, 2 ** 26]]) assert.equal(safeMultiply(a, b), undefined);
  assert.equal(safeAdd(10, 6), 16);
  assert.equal(safeAdd(max - 1, 1), max);
  for (const [a, b] of [[max, 1], [max - 1, 2], [-max, -1]]) assert.equal(safeAdd(a, b), undefined);
});

test("a tier adds half the enchantment levels, within the base tier and 10", () => {
  for (const [base, levels, want] of [
    [4, [], 4],
    [4, [3, 2], 6],
    [4, [1], 4],
    [7, [5, 5, 5], 10],
    [4, [-5], 4],
    [4, [-1000, 4], 6],
    [4, Array(1000).fill(-255), 4],
    [1, Array(1000).fill(255), 10],
    [1, [max, max], 10],
    [1, Array(17).fill(1), 9],
    [1, Array(18).fill(1), 10],
    [10, [255], 10],
  ]) {
    assert.equal(computeTier(base, levels), want, `${base} + ${levels.slice(0, 5)}`);
  }
});

test("which writes count as coming from another site", () => {
  const base = "https://vault.example.com";
  const ask = (method, headers = {}, host = "vault.example.com") =>
    crossOriginAllowed({ method, url: `http://${host}/`, headers: new Headers({ Host: host, ...headers }) }, base);
  // A mod sends neither header.
  assert.equal(ask("POST"), true);
  assert.equal(ask("POST", { "Sec-Fetch-Site": "same-origin" }), true);
  assert.equal(ask("POST", { "Sec-Fetch-Site": "none" }), true);
  assert.equal(ask("POST", { "Sec-Fetch-Site": "same-site", Origin: "https://other.example.com" }), false);
  assert.equal(ask("PUT", { "Sec-Fetch-Site": "cross-site", Origin: "https://example.org" }), false);
  // Browsers without Sec-Fetch-Site.
  assert.equal(ask("POST", { Origin: "https://other.example.com" }), false);
  assert.equal(ask("DELETE", { Origin: "null" }), false);
  assert.equal(ask("POST", { Origin: base }, "internal:8080"), true);
  assert.equal(ask("GET", { "Sec-Fetch-Site": "cross-site" }), true);
});

test("the settings a vault cannot run without, and the administrator list", () => {
  const env = { BASE_URL: "a", ADMIN_BASE_URL: "b", DISCORD_CLIENT_ID: "c", DISCORD_CLIENT_SECRET: "d" };
  assert.deepEqual(missingSettings(env), []);
  assert.deepEqual(missingSettings({ ...env, ADMIN_BASE_URL: "", DISCORD_CLIENT_SECRET: undefined }), ["ADMIN_BASE_URL", "DISCORD_CLIENT_SECRET"]);
  assert.deepEqual([...adminIds({ ADMIN_DISCORD_IDS: " 1, 2,,3 " })], ["1", "2", "3"]);
  assert.equal(adminIds({}).size, 0);
});
