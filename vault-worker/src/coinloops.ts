// Ways to turn goods bought from the shop into more coins than they cost, by
// crafting, smelting or trading them in the game. The shop's own prices cannot
// show this: each item is fine by itself. Vanilla Java Edition, full villager
// prices; discounts make a trade worth more. Trade amounts are from
// https://minecraft.fandom.com/wiki/Trading.

export interface Conversion {
  how: string;
  /** Item ids without "minecraft:", with how many go in. */
  from: Record<string, number>;
  to: Record<string, number>;
}

const craft = (how: string, from: Record<string, number>, to: Record<string, number>): Conversion => ({ how, from, to });

/** Nine of one make a block, and a block gives the nine back. */
const packed = (small: string, block: string, back = true): Conversion[] => [
  craft(`Craft ${block}`, { [small]: 9 }, { [block]: 1 }),
  ...(back ? [craft(`Unpack ${block}`, { [block]: 1 }, { [small]: 9 })] : []),
];

const woods = ["oak", "spruce", "birch", "jungle", "acacia", "dark_oak", "mangrove", "cherry", "pale_oak"];
const trade = (villager: string, item: string, count: number): Conversion =>
  craft(`Trade to a ${villager}`, { [item]: count }, { emerald: 1 });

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

/** The conversions that pay more than they cost at these prices, the most profitable first. */
export function coinLoops(game: string, priceOf: (item: string) => Price | undefined): Loop[] {
  const total = (amounts: Record<string, number>, side: keyof Price): number | undefined => {
    let sum = 0;
    for (const [item, count] of Object.entries(amounts)) {
      const price = priceOf(item)?.[side];
      if (price === undefined) return undefined;
      sum += price * count;
    }
    return sum;
  };
  return (Object.hasOwn(conversions, game) ? conversions[game]! : [])
    .flatMap((conversion) => {
      const cost = total(conversion.from, "buy");
      const paid = total(conversion.to, "sell");
      return cost === undefined || paid === undefined || paid <= cost ? [] : [{ ...conversion, cost, paid }];
    })
    .sort((a, b) => b.paid - b.cost - (a.paid - a.cost));
}
