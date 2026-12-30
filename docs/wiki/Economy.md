# MMO CPG — Economy

Coins, vault slots, the resource shop and, much later, an auction house. Operators can change every number here on the [Admin Dashboard](Admin-Dashboard); the defaults have not been play-tested at scale.

## Coins

A currency moves value between games without translating items: sell in one game, spend in another. That takes far less work per game than item translation, so **coins come first** and item transfer comes later.

- A player has one balance, shared across games.
- Coins are earned only by selling resources in the [shop](#resource-shop). There is no faucet, and they cannot be bought.
- Coins have no monetary value. The only thing that may ever be paid for is access to the maintainer's own servers, to cover hosting ([Decisions](Decisions) #26).
- Later, a game with its own currency (Fallout caps) may convert at a set ratio. This is not built. Stardew gold never exchanges with coins ([Decisions](Decisions) #35).

## Vault storage

The vault has limited slots on purpose. A stack costs one slot at any quantity, though stacks from different games or sources (bought, client import, server import) stay apart.

A new vault has 25 slots. You buy more on the web dashboard, 5 at a time, at `cost(band) = round(50 * 1.15^(band-1))` coins (50, 57, 66, 76, 87, 101, ...), up to 1000 ([Decisions](Decisions) #15). Slots give coins a lasting use.

## Resource shop

A curated shop per game, for **resources only**: ores, building materials, crops and other gathered or raised goods. Weapons, armor and tools are left for the auction house.

- **Buying costs more than selling pays,** so selling and buying back loses money.
- **No loop across games:** each item's lowest buy price anywhere stays above its highest sell price ([Decisions](Decisions) #21). The vault refuses a price save that breaks this.
- Prices should make playing the game a better way to get a resource than the shop.
- **No free coins from crafting:** buying goods and only crafting or smelting them must not make coins. Some work in the game has to come first.
- **Villager trades may pay a little:** a way that needs a villager trade each time counts as work, and may gain at most a quarter over the cost at full villager prices. Discounted villagers can pay more ([method](https://github.com/nate-griff/MMO-CPG/blob/main/docs/economy/crop-pricing.md#coin-loops)).
- **One balancing pass is still to come.** The defaults have not had an in-depth economy balance.
- The shop is on the web dashboard and in each game's mod.
- **The shop trusts what a client reports.** A game server running the mod is harder to cheat than a player's own game, but the vault cannot check either. Give accounts only to people you trust ([Decisions](Decisions) #24).

### Selling limits

A player can sell at most 2,000 items a minute, 10,000 an hour and 500,000 coins' worth an hour, across every game. An administrator can change all three. One full stack sold from the game can pass a limit when nothing else counts against it.

### Minecraft's default table

161 listings: ores and ingots, crops and food, mob drops, building blocks and rare items. Sell prices run from 1 coin (basalt, tuff) to about 160,000 (netherite block). Buy prices are at least about twice the sell price. Where a sell price was lowered to close a villager trading loop or to reprice a crop, the gap is much wider. The maintainer tuned the table from a public item-value spreadsheet (`docs/economy/initial-economy-table.csv`).

An item's starting tier comes from its sell price: `clamp(floor(2 × ln(sellPrice)), 1, 10)`. Tools, weapons and armor are tiered by Minecraft's tech ladder instead.

### Stardew Valley's default table

222 goods: crops, fruit, forage, fish, animal goods, ores, gems, building goods and seeds. Only normal quality is bought, and some goods are only sold to players. The full list and its rules are in [stardew-shop.md](https://github.com/nate-griff/MMO-CPG/blob/main/docs/economy/stardew-shop.md).

The first seven crops are priced by how long they take to grow ([method](https://github.com/nate-griff/MMO-CPG/blob/main/docs/economy/crop-pricing.md)). Each pair is sell / buy.

| Crop | Stardew | Minecraft |
|---|---|---|
| Parsnip | 18 / 36 | none |
| Potato | 16 / 32 | 2 / 32 |
| Beetroot | 11 / 22 | 2 / 22 |
| Carrot | 15 / 30 | 3 / 30 |
| Cauliflower | 53 / 106 | none |
| Wheat | 31 / 62 | 13 / 62 |
| Pumpkin | 120 / 360 | 120 / 360 |

Nobody has yet spent coins across the two games.

## Auction house (unscheduled)

An unscheduled [Roadmap](Roadmap) idea for weapons, armor and tools, modeled on Hypixel Skyblock: a listed item is held in escrow, players bid coins, listing costs a fee, and the winner's item arrives in their vault. Details are open ([Decisions](Decisions) F).

## Citizenship tiers

A curated shop is part of first and second class; bare currency conversion is the minimum for third. See [Games](Games#citizenship-tiers).
