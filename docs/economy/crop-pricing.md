# Crop pricing across games

Coins are shared between games, so a farm tile should earn about the same per hour of real play whichever game it is in. A crop that takes three hours to grow has to pay more than one that takes twenty minutes.

## Method

**Earning rate** = sell price × crops per harvest ÷ real hours per harvest, in coins per farm tile per hour.

Minecraft is the anchor: its sell prices do not change.

1. **If Minecraft grows the same crop as a field crop** (wheat, carrot, potato, beetroot), the other game's crop earns the same rate as Minecraft's.
2. **Otherwise** (no Minecraft version, or a stem crop such as pumpkin), it earns the reference rate: the average of the four Minecraft field crops, currently 18.6.
3. **Sell price** = rate × hours per harvest ÷ crops per harvest, rounded to the nearest coin.
4. **Floor:** never below what Minecraft pays for the same crop. A slower crop must not pay less per item.
5. **Buy price** = twice the highest sell price of that crop in any game (three times from a sell price of 100). The same buy price applies in every game that sells the crop, which also satisfies custody rule 7.

## Inputs

### Minecraft (Java Edition)

Assumes hydrated farmland, rows alternated so that growth chance is 1/3 per random tick, light 9 or more, a random tick every 68.27 seconds on average, no bone meal, no Fortune.

| Crop | Time to mature | Crops per harvest, after replanting | Sell | Rate |
|---|---|---|---|---|
| Wheat | 23.89 min | 1 | 13 | 32.6 |
| Carrot | 23.89 min | 2.71 (2 to 5 drop, one is replanted) | 3 | 20.4 |
| Potato | 23.89 min | 2.71 | 2 | 13.6 |
| Beetroot | 15.36 min (3 stages, a third of random ticks skipped) | 1 | 2 | 7.8 |

### Stardew Valley 1.6

A day is taken as 860 seconds, a full day from 6am to 2am. Assumes watering every day (by sprinkler, so it costs no time), no fertilizer or Speed-Gro, no Agriculturist profession, and normal quality, the only quality that sells.

| Crop | Days | Real time | Crops per harvest |
|---|---|---|---|
| Parsnip | 4 | 57 min | 1 |
| Cauliflower | 12 | 2 h 52 min | 1 |
| Potato | 6 | 1 h 26 min | 1.25 |
| Beetroot | 6 | 1 h 26 min | 1 |
| Carrot | 3 | 43 min | 1 |
| Wheat | 4 | 57 min | 1 |
| Pumpkin | 13 | 3 h 6 min | 1 |

## Prices (migration 00014)

Sell / buy in coins. Rate is per tile per hour.

| Crop | Stardew before | Stardew after | Stardew rate | Minecraft before | Minecraft after |
|---|---|---|---|---|---|
| Parsnip | 2 / 6 | 18 / 36 | 2.1 → 18.8 | none | none |
| Cauliflower | 6 / 16 | 53 / 106 | 2.1 → 18.5 | none | none |
| Potato | 2 / 6 | 16 / 32 | 1.7 → 14.0 | 2 / 6 | 2 / 32 |
| Beetroot | 2 / 6 | 11 / 22 | 1.4 → 7.7 | 2 / 6 | 2 / 22 |
| Carrot | 3 / 8 | 15 / 30 | 4.2 → 20.9 | 3 / 8 | 3 / 30 |
| Wheat | 13 / 28 | 31 / 62 | 13.6 → 32.4 | 13 / 28 | 13 / 62 |
| Pumpkin | 120 / 360 | 120 / 360 (floor) | 38.6 | 120 / 360 | 120 / 360 |

An existing vault gets a crop's new prices only if every listing of that crop is still as shipped. A crop an administrator has edited, added or removed in any game keeps its old prices everywhere.

## Adding a crop

1. Look up its grow time and crops per harvest, and convert to real hours.
2. Apply the method above.
3. Seed it in a new numbered migration in `vault-worker/migrations/`. Raise the other game's buy price if step 5 asks for it.
4. Add it to the crop price test in `vault-worker/test/migrations.test.mjs`, and add the migration to the checksums there.

## What this does not cover

- **Minecraft pumpkin is far above the rest.** A mature stem keeps producing: about one pumpkin every 3.4 to 14 minutes, depending on how many sides are free. That is at least about 260 coins per tile per hour, against 8 to 33 for field crops. Melons behave the same way. Their prices are unchanged here.
- Other Minecraft crops and plants (melon, sugar cane, cactus, kelp, nether wart and the rest) have not been checked against this method.
- Effort other than time: planting, harvesting and watering by hand, farm size, automation, seed costs in Stardew gold, seasons.

## Sources

Read on 2026-12-28.

- Stardew day length: <https://stardewvalleywiki.com/Time> (its Day Cycle page gives a shorter figure, 810 seconds)
- Stardew grow times: <https://www.stardewvalleywiki.com/Crop>
- Stardew extra potatoes: <https://stardewvalleywiki.com/Potato>
- Minecraft random ticks and growth chance: <https://mccalc.wiki/guides/crop-growth-mechanics>, <https://minecraftnerds.com/redstone-farms/crop-growth-random-tick-math/>. The beetroot time here is worked from the game's two rolls (advance on 2 of 3 random ticks, then the usual 1/3); the second page gives a figure twice as long.
- Minecraft drops: <https://minecraft.fandom.com/wiki/Carrot>, <https://minecraft.fandom.com/wiki/Potato>
- Minecraft stem fruit: <https://chunkbase.com/tutorials/theory/melon-pumpkin-growth> (written for an old version)

## Coin loops

Two rules hold for what the shop pays:

- Buying goods and only crafting or smelting them must not make coins. Some work
  in the game has to come first.
- A way that needs a villager trade each time is work, like an automatic farm, so
  it may make a little: the shop pays at most a quarter more than the goods cost,
  at full villager prices (`villagerMargin` in `vault-worker/src/coinloops.ts`).

The **Coin loops** check on the admin site lists, for each item that breaks
either rule at the saved prices, the way to get it. The list of crafts and trades
is written by hand and covers what can be done with bought goods alone, so
finding nothing does not prove that there is nothing. The wandering trader is not
counted, since its offers are random and rare.

Sand smelted to glass and cut to panes buys an emerald from a cartographer for
about 25 coins, which is the cheapest emerald. That is why emeralds sell for 25,
and why goods villagers sell for emeralds (pumpkin pies, quartz blocks, bread,
golden carrots and others) sell for little. What a traded block drops counts
too: a fisherman's campfire breaks into two charcoal, so charcoal sells for 30.
Discounts lower the cost of a trade further, down to a single item, so a
discounted villager can pay more than the rule allows. A fuller balance of the economy is still to be done.

