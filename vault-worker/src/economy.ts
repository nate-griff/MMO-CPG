// The coin and tier arithmetic. Numbers past 2^53 lose precision in JavaScript,
// so every result is checked to be a safe integer.

export const maxTradeQuantity = 10_000;

export function safeMultiply(a: number, b: number): number | undefined {
  const result = a * b;
  return Number.isSafeInteger(result) ? result : undefined;
}

export function safeAdd(a: number, b: number): number | undefined {
  const result = a + b;
  return Number.isSafeInteger(result) ? result : undefined;
}

export function computeTier(baseTier: number, enchantLevels: number[]): number {
  const cap = Math.max((10 - baseTier) * 2, 0);
  let sum = 0;
  for (const level of enchantLevels) {
    if (level > 0 && sum < cap) sum += Math.min(level, cap - sum);
  }
  return Math.min(baseTier + Math.trunc(sum / 2), 10);
}

export interface EconomyConfig {
  starting_slots: number;
  slots_per_band: number;
  band_base_cost: number;
  band_growth_percent: number;
  max_slots: number;
  sell_items_per_minute: number;
  sell_items_per_hour: number;
  sell_coins_per_hour: number;
}

export function bandCost(config: EconomyConfig, band: number): number {
  const cost = config.band_base_cost * (1 + config.band_growth_percent / 100) ** (band - 1);
  return cost >= Number.MAX_SAFE_INTEGER ? Number.MAX_SAFE_INTEGER : Math.round(cost);
}

export function nextBandCost(config: EconomyConfig, currentSlots: number): { cost: number; atMax: boolean } {
  if (currentSlots >= config.max_slots) return { cost: 0, atMax: true };
  const band = Math.max(Math.trunc((currentSlots - config.starting_slots) / config.slots_per_band) + 1, 1);
  return { cost: bandCost(config, band), atMax: false };
}

export const hasCapacity = (used: number, slots: number) => used < slots;
