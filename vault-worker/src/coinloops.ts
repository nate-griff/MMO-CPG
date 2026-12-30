// Ways to turn goods bought from the shop into more coins than they should, by
// crafting, smelting or trading them in the game, in any number of steps.
// Crafting and smelting alone may not make coins at all. A way that includes a
// villager trade is work in the game, and may make a little: the shop may pay up
// to villagerMargin times what the goods cost. The
// shop's own prices cannot show this: each item is fine by itself. Vanilla Java
// Edition, full villager prices; discounts make a trade worth more. Trade
// amounts are from https://minecraft.fandom.com/wiki/Trading. The list is
// written by hand, so finding nothing does not prove that there is nothing.
// Every conversion makes one kind of item.

export interface Conversion {
  how: string;
  /** Item ids without "minecraft:", with how many go in. */
  from: Record<string, number>;
  to: Record<string, number>;
  /** Needs a villager. */
  villager?: boolean;
}

const craft = (how: string, from: Record<string, number>, to: Record<string, number>): Conversion => ({ how, from, to });

/** Nine of one make a block, and a block gives the nine back. */
const packed = (small: string, block: string, back = true): Conversion[] => [
  craft(`Craft ${block}`, { [small]: 9 }, { [block]: 1 }),
  ...(back ? [craft(`Unpack ${block}`, { [block]: 1 }, { [small]: 9 })] : []),
];

const woods = ["oak", "spruce", "birch", "jungle", "acacia", "dark_oak", "mangrove", "cherry", "pale_oak"];
const trade = (villager: string, item: string, count: number): Conversion => ({
  ...craft(`Trade to a ${villager}`, { [item]: count }, { emerald: 1 }),
  villager: true,
});
/** A villager selling: emeralds, and sometimes goods too, for goods. */
const offer = (villager: string, emeralds: number, item: string, count: number, also: Record<string, number> = {}): Conversion => ({
  ...craft(`Trade emeralds with a ${villager}`, { emerald: emeralds, ...also }, { [item]: count }),
  villager: true,
});
/** Two dyes, or a dye and white dye, make two of a third. */
const mix = (first: string, second: string, out: string): Conversion =>
  craft(`Mix ${out}`, { [first]: 1, [second]: 1 }, { [out]: 2 });

const dyes = ["white", "blue", "brown", "red", "green", "lime", "light_blue", "cyan", "purple", "pink", "magenta"];

export const conversions: Record<string, Conversion[]> = {
  minecraft: [
    ...woods.flatMap((wood) => [
      craft("Craft planks", { [`${wood}_log`]: 1 }, { [`${wood}_planks`]: 4 }),
      craft("Craft wood", { [`${wood}_log`]: 4 }, { [`${wood}_wood`]: 3 }),
      craft("Craft sticks", { [`${wood}_planks`]: 2 }, { stick: 4 }),
      craft("Smelt into charcoal", { [`${wood}_log`]: 1 }, { charcoal: 1 }),
    ]),
    craft("Craft planks", { bamboo: 9 }, { bamboo_planks: 2 }),
    craft("Craft torches", { coal: 1, stick: 1 }, { torch: 4 }),
    craft("Craft torches", { charcoal: 1, stick: 1 }, { torch: 4 }),
    ...packed("coal", "coal_block"),
    ...packed("iron_nugget", "iron_ingot"),
    ...packed("iron_ingot", "iron_block"),
    ...packed("gold_nugget", "gold_ingot"),
    ...packed("gold_ingot", "gold_block"),
    ...packed("diamond", "diamond_block"),
    ...packed("emerald", "emerald_block"),
    ...packed("lapis_lazuli", "lapis_block"),
    ...packed("redstone", "redstone_block"),
    ...packed("netherite_ingot", "netherite_block"),
    ...packed("slime_ball", "slime_block"),
    ...packed("wheat", "hay_block"),
    craft("Smelt and craft a block", { kelp: 9 }, { dried_kelp_block: 1 }),
    craft("Craft netherite", { netherite_scrap: 4, gold_ingot: 4 }, { netherite_ingot: 1 }),
    craft("Craft bread", { wheat: 3 }, { bread: 1 }),
    craft("Craft cookies", { wheat: 2, cocoa_beans: 1 }, { cookie: 8 }),
    craft("Craft seeds", { pumpkin: 1 }, { pumpkin_seeds: 4 }),
    craft("Craft a pie", { pumpkin: 1, sugar: 1, egg: 1 }, { pumpkin_pie: 1 }),
    craft("Craft sugar", { sugar_cane: 1 }, { sugar: 1 }),
    craft("Craft paper", { sugar_cane: 3 }, { paper: 3 }),
    craft("Craft a book", { paper: 3, leather: 1 }, { book: 1 }),
    craft("Craft bone meal", { bone: 1 }, { bone_meal: 3 }),
    craft("Craft blaze powder", { blaze_rod: 1 }, { blaze_powder: 2 }),
    craft("Craft wind charges", { breeze_rod: 1 }, { wind_charge: 4 }),
    craft("Craft an eye of ender", { ender_pearl: 1, blaze_powder: 1 }, { ender_eye: 1 }),
    craft("Craft a golden apple", { gold_ingot: 8, apple: 1 }, { golden_apple: 1 }),
    craft("Craft a golden carrot", { gold_nugget: 8, carrot: 1 }, { golden_carrot: 1 }),
    craft("Craft TNT", { gunpowder: 5, sand: 4 }, { tnt: 1 }),
    craft("Craft rockets", { gunpowder: 1, paper: 1 }, { firework_rocket: 3 }),
    craft("Craft arrows", { flint: 1, stick: 1, feather: 1 }, { arrow: 4 }),
    craft("Craft glowstone", { glowstone_dust: 4 }, { glowstone: 1 }),
    craft("Break glowstone", { glowstone: 1 }, { glowstone_dust: 4 }),
    craft("Craft a quartz block", { quartz: 4 }, { quartz_block: 1 }),
    craft("Break gravel", { gravel: 1 }, { flint: 1 }),
    craft("Break a campfire", { campfire: 1 }, { charcoal: 2 }),
    craft("Break a bookshelf", { bookshelf: 1 }, { book: 3 }),
    craft("Craft andesite", { diorite: 1, cobblestone: 1 }, { andesite: 2 }),
    craft("Craft diorite", { cobblestone: 2, quartz: 2 }, { diorite: 2 }),
    craft("Craft granite", { diorite: 1, quartz: 1 }, { granite: 1 }),
    craft("Smelt stone", { cobblestone: 1 }, { stone: 1 }),
    craft("Cook", { beef: 1 }, { cooked_beef: 1 }),
    craft("Cook", { chicken: 1 }, { cooked_chicken: 1 }),
    craft("Cook", { cod: 1 }, { cooked_cod: 1 }),
    craft("Cook", { mutton: 1 }, { cooked_mutton: 1 }),
    craft("Cook", { porkchop: 1 }, { cooked_porkchop: 1 }),
    craft("Cook", { rabbit: 1 }, { cooked_rabbit: 1 }),
    craft("Cook", { salmon: 1 }, { cooked_salmon: 1 }),
    craft("Cook", { potato: 1 }, { baked_potato: 1 }),
    craft("Smelt glass", { sand: 1 }, { glass: 1 }),
    craft("Craft glass panes", { glass: 6 }, { glass_pane: 16 }),
    craft("Craft glass bottles", { glass: 3 }, { glass_bottle: 3 }),
    craft("Craft white wool", { string: 4 }, { white_wool: 1 }),
    craft("Craft white dye", { bone_meal: 1 }, { white_dye: 1 }),
    craft("Craft blue dye", { lapis_lazuli: 1 }, { blue_dye: 1 }),
    craft("Craft brown dye", { cocoa_beans: 1 }, { brown_dye: 1 }),
    craft("Craft red dye", { beetroot: 1 }, { red_dye: 1 }),
    craft("Smelt green dye", { cactus: 1 }, { green_dye: 1 }),
    mix("green_dye", "white_dye", "lime_dye"),
    mix("blue_dye", "white_dye", "light_blue_dye"),
    mix("blue_dye", "green_dye", "cyan_dye"),
    mix("blue_dye", "red_dye", "purple_dye"),
    mix("red_dye", "white_dye", "pink_dye"),
    mix("purple_dye", "pink_dye", "magenta_dye"),
    craft("Craft a compass", { iron_ingot: 4, redstone: 1 }, { compass: 1 }),
    craft("Fill a bucket with lava", { iron_ingot: 3 }, { lava_bucket: 1 }),
    craft("Craft tripwire hooks", { iron_ingot: 1, stick: 1, oak_planks: 1 }, { tripwire_hook: 2 }),
    craft("Craft sticks", { bamboo: 2 }, { stick: 1 }),
    ...["oak", "spruce"].map((wood) => craft("Craft a boat", { [`${wood}_planks`]: 5 }, { boat: 1 })),

    // Villagers pay one emerald for these.
    trade("librarian or cartographer", "paper", 24),
    trade("librarian", "book", 4),
    trade("fletcher", "stick", 32),
    trade("fletcher", "feather", 24),
    trade("weaponsmith", "flint", 24),
    trade("fletcher", "string", 14),
    trade("cleric", "rotten_flesh", 32),
    trade("cleric", "gold_ingot", 3),
    trade("cleric", "rabbit_foot", 2),
    trade("cleric", "nether_wart", 22),
    trade("butcher", "mutton", 7),
    trade("butcher", "rabbit", 4),
    trade("butcher", "chicken", 14),
    trade("butcher", "porkchop", 7),
    trade("butcher", "beef", 10),
    trade("butcher", "dried_kelp_block", 10),
    trade("fisherman", "tropical_fish", 6),
    trade("fisherman", "pufferfish", 4),
    trade("fisherman", "cod", 15),
    trade("fisherman", "salmon", 13),
    trade("fisherman", "coal", 10),
    trade("fisherman", "string", 20),
    trade("toolsmith, armorer or weaponsmith", "coal", 15),
    trade("toolsmith, armorer or weaponsmith", "iron_ingot", 4),
    trade("toolsmith or weaponsmith", "diamond", 1),
    trade("leatherworker", "leather", 6),
    trade("farmer", "wheat", 20),
    trade("farmer", "potato", 26),
    trade("farmer", "carrot", 22),
    trade("farmer", "beetroot", 15),
    trade("farmer", "pumpkin", 6),
    trade("mason", "stone", 20),
    trade("mason", "granite", 16),
    trade("mason", "andesite", 16),
    trade("mason", "diorite", 16),
    trade("mason", "quartz", 12),
    trade("cartographer", "glass_pane", 11),
    trade("cartographer", "compass", 1),
    trade("armorer", "lava_bucket", 1),
    trade("cleric", "glass_bottle", 9),
    trade("shepherd", "white_wool", 18),
    ...dyes.map((dye) => trade("shepherd", `${dye}_dye`, 12)),
    trade("fletcher", "tripwire_hook", 8),
    trade("fisherman", "boat", 1),

    offer("butcher", 1, "cooked_porkchop", 5),
    offer("butcher", 1, "cooked_chicken", 8),
    offer("cleric", 1, "redstone", 2),
    offer("cleric", 1, "lapis_lazuli", 1),
    offer("cleric", 4, "glowstone", 1),
    offer("cleric", 5, "ender_pearl", 1),
    offer("cleric", 3, "experience_bottle", 1),
    offer("farmer", 1, "bread", 6),
    offer("farmer", 1, "pumpkin_pie", 4),
    offer("farmer", 1, "apple", 4),
    offer("farmer", 3, "cookie", 18),
    offer("farmer", 3, "golden_carrot", 3),
    offer("fisherman", 1, "cooked_cod", 6, { cod: 6 }),
    offer("fisherman", 1, "cooked_salmon", 6, { salmon: 6 }),
    offer("fisherman", 2, "campfire", 1),
    offer("librarian", 9, "bookshelf", 1),
    offer("fletcher", 1, "arrow", 16),
    offer("fletcher", 1, "flint", 10, { gravel: 10 }),
    offer("librarian", 1, "glass", 4),
    offer("mason", 1, "quartz_block", 1),
  ],
};

export interface Price {
  sell: number;
  buy: number;
}

export interface Loop extends Conversion {
  /** Coins to buy what goes in, and coins paid for what comes out. */
  cost: number;
  paid: number;
}

/**
 * The fewest coins one of each item can be had for, by buying it or by making it
 * from things had that way, and the conversion that made it where that is
 * cheaper than buying.
 */
function cheapest(list: Conversion[], priceOf: (item: string) => Price | undefined) {
  const cost = new Map<string, number>();
  const via = new Map<string, Conversion>();
  for (const item of new Set(list.flatMap((c) => Object.keys({ ...c.from, ...c.to })))) {
    const price = priceOf(item);
    if (price) cost.set(item, price.buy);
  }
  // No chain worth following is longer than the list, so this ends even if the
  // list ever held a cycle that multiplies goods.
  for (let round = 0, changed = true; changed && round < list.length; round++) {
    changed = false;
    for (const conversion of list) {
      const [out, count] = Object.entries(conversion.to)[0]!;
      let unit = 0;
      for (const [item, amount] of Object.entries(conversion.from)) unit += ((cost.get(item) ?? Infinity) * amount) / count;
      if (unit < (cost.get(out) ?? Infinity) - 1e-9) {
        cost.set(out, unit);
        via.set(out, conversion);
        changed = true;
      }
    }
  }
  return { cost, via };
}

/**
 * What to buy and do to end up with a whole number of an item, using the fewest
 * of it that needs no part of a craft or trade.
 */
function recipe(target: string, via: Map<string, Conversion>) {
  const bought = new Map<string, number>(); // per one of the target
  const runs = new Map<Conversion, number>(); // per one of the target, inputs before outputs
  const need = (item: string, amount: number, above: Set<string>) => {
    const conversion = via.get(item);
    if (!conversion || above.has(item)) {
      bought.set(item, (bought.get(item) ?? 0) + amount);
      return;
    }
    const times = amount / conversion.to[item]!;
    for (const [input, count] of Object.entries(conversion.from)) need(input, count * times, new Set(above).add(item));
    runs.set(conversion, (runs.get(conversion) ?? 0) + times);
  };
  need(target, 1, new Set());

  const whole = (n: number) => [...runs.values()].every((times) => Math.abs(times * n - Math.round(times * n)) < 1e-6);
  let batch = 1;
  while (batch < 100_000 && !whole(batch)) batch++;

  return {
    how: [...new Set([...runs.keys()].map((c) => c.how))].join(", then "),
    from: Object.fromEntries([...bought].map(([item, amount]) => [item, Math.round(amount * batch)])),
    to: { [target]: batch },
    villager: [...runs.keys()].some((c) => c.villager),
  };
}

/** The most the shop may pay for what a villager trade went into, against what the goods cost. */
export const villagerMargin = 1.25;

/** Items the shop pays too much for, given the way the list makes each most cheaply. */
function tooDear(list: Conversion[], priceOf: (item: string) => Price | undefined, margin: number): Loop[] {
  const { cost, via } = cheapest(list, priceOf);
  return [...via.keys()].flatMap((item) => {
    const sell = priceOf(item)?.sell;
    if (sell === undefined || sell <= cost.get(item)!) return [];
    const way = recipe(item, via);
    const spent = Object.entries(way.from).reduce((sum, [from, count]) => sum + priceOf(from)!.buy * count, 0);
    const paid = sell * way.to[item]!;
    return paid <= spent * (way.villager ? margin : 1) ? [] : [{ ...way, cost: spent, paid }];
  });
}

/**
 * For each item the shop pays too much for, the way to get it, the best return
 * first: any gain by crafting alone, and more than villagerMargin with a villager.
 */
export function coinLoops(game: string, priceOf: (item: string) => Price | undefined): Loop[] {
  const list = Object.hasOwn(conversions, game) ? conversions[game]! : [];
  // Looked for apart, so that a cheaper way through a villager cannot hide one.
  const crafted = tooDear(list.filter((c) => !c.villager), priceOf, 1);
  const seen = new Set(crafted.map((loop) => Object.keys(loop.to)[0]));
  const traded = tooDear(list, priceOf, villagerMargin).filter((loop) => loop.villager && !seen.has(Object.keys(loop.to)[0]));
  return [...crafted, ...traded].sort((a, b) => b.paid / b.cost - a.paid / a.cost);
}
