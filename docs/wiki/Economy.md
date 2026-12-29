# MMO CPG — Economy

The vault's value-abstraction layer: a shared currency, vault storage capacity, a resource shop, and (much later) a player-driven auction house. Read [Vision](Vision) layer 5 and [Architecture](Architecture)'s Wallet/VaultCapacity section first — this page is the product-level design, those are the schema.

**Every number on this page is illustrative, not final.** Slot counts, prices, ratios, and fees all need real balancing against actual per-game item data, which doesn't exist until adapters are built. Treat every figure below as "a number of this rough shape," not a spec to implement literally — see the open questions in [Decisions](Decisions).

None of these numbers are hardcoded into adapter or vault-service code. They're all set through the [Admin Backend](Architecture#admin-backend) — a separate, operator-only surface (its own origin and Discord login, gated by a Discord-ID allowlist in `.env`; see [Admin Dashboard](Admin-Dashboard)) that lets whoever runs a given vault instance tune their own economy: starting slots, expansion pricing, and per-game shop allowlists/prices. The illustrative numbers below are sensible defaults, not fixed constants — a self-hoster running their own instance for a friend group could reasonably run a looser economy than the official instance.

## Why a currency, and why now

[Architecture](Architecture) layers 2-3 (canonical items + category import rules) are designed to let an item move natively between games — a diamond sword can become a Minecraft sword or a Skyrim sword. But not everything has a sensible native equivalent in every game, and building translation rules for every category pair is real, ongoing design work per game.

A shared currency sidesteps that for the common case: sell something in one game, get vault coins, spend or convert those coins in another. It's a smaller lift per game than full item translation, and it's what actually delivers the "grind here, benefit there" pitch when a good item translation doesn't exist (there's no sensible Fallout equivalent of a Minecraft diamond pickaxe, but there's an obvious answer for "what's a stack of diamonds worth").

**Coins come first.** Value moves between games by selling resources for coins and buying with coins elsewhere; item-to-item transfer comes later, with its own design (see the [item custody rules](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-item-custody-rules-design.md)). Vault currency ships as its own milestone ([Roadmap](Roadmap) Phase 0.5), before the first game's item round-trip is even done.

## Vault currency (coins)

A player has one coin balance (`Wallet`, see [Architecture](Architecture)), shared across every game — not a separate balance per game. Two ways to spend or acquire coins, and a given game adapter can support either, both, or neither depending on what makes sense for it:

1. **Ratio conversion to/from a game's native currency** — e.g. convert vault coins to Fallout caps at a set ratio, or convert caps earned in-game back to coins. Makes sense for games with their own meaningful in-game currency (Fallout's caps). Stardew gold is the exception: it has no exchange with coins ([Decisions](Decisions) #35).
2. **Direct coin-for-item spend** — buy an allowlisted resource item (e.g. ammo) straight with coins, no native-currency detour. Makes sense for games without a strong native currency of their own (Minecraft, Rust), and is how Stardew works.

Coins are earned by selling allowlisted resources through the [resource shop](#resource-shop) below — there's no other minting path (no faucet, and no buying coins with real money). Coins have no monetary value. The only thing that may ever be paid for is access to the maintainer's own servers, to cover hosting ([Decisions](Decisions) #26).

## Vault storage capacity

The vault has a slot limit, not unlimited storage — this is a deliberate scarcity mechanic, not an implementation shortcut. A stored stack of one item type (a stack of diamonds, one pipe pistol, that pistol's ammo) each cost one slot, regardless of the quantity within the stack — this mirrors a native in-game inventory's stack-slot model, not a raw item count. Stacks of the same item stay apart if they came from different games or were vouched for by different callers (bought, imported by your own game, or imported by a server).

**Default curve (Phase 0.5, see [Decisions](Decisions) #15):** 25 starting slots. Expansion is purchased with coins in +5-slot bands, cost growing exponentially — `cost(band) = round(50 * 1.15^(band-1))` coins, i.e. 50, 57, 66, 76, 87, 101, 116, 133, 153, 176, ... — up to a 1000-slot ceiling that functions as a distant soft-cap rather than a realistic target, given the growth rate. These are still defaults, not fixed constants: all of it (`EconomyConfig` — starting slots, band size, cost curve, max) is set per-instance through the [Admin Backend](Architecture#admin-backend).

This is also one of the two things (alongside the resource shop) that gives coins ongoing utility beyond a single conversion — a player who's earned a lot of coins has a reason to keep earning them (bigger vault) even after they've bought what they immediately wanted.

## Resource shop

A limited, per-game, curated shop — **resources only**. Ores, ammunition components, building materials, crops: things that are fungible, stackable, and don't carry build-defining choices. Explicitly **excludes** weapons, armor, tools, and other utility/equipment items — those are what the [auction house](#auction-house-long-term-unscheduled) is for, once it exists.

Rules that hold for every game's shop, not just balancing details:
- **Sell price ≠ buy price, and buy is always the more expensive direction.** Not 1:1 in either direction — round-tripping (sell then immediately buy back) should be a losing trade, so the shop can't be used to launder coins into infinite items or vice versa.
- **No loop across games.** The lowest buy price of an item type, across all games, stays above its highest sell price ([Decisions](Decisions) #21). The vault refuses a price save that would break this.
- **Both prices sit below the item's native in-game economy value.** The shop should never be the *best* way to acquire or offload a resource inside that game — playing the game normally should always beat routing through the vault. This keeps the shop a cross-game bridge, not a replacement for each game's own economy.
- **Curated allowlist, not "everything sellable."** Each game adapter defines its own small set of shop-eligible resources (e.g. Minecraft: the common ores + a few building blocks; Fallout: ammo components + junk/building materials; Stardew: base crops). A large, deliberately maintained allowlist is part of what [Games](Games) calls First/Second-class citizenship.
- **Available both on the web dashboard and in-game**, for games with a native-UI vault integration (first-class citizenship). Games without one still get the web dashboard shop.
- **Allowlist and prices are operator-configured**, per game, through the [Admin Backend](Architecture#admin-backend)'s `ShopListing` table — not hardcoded in the adapter. An adapter ships a *default* starting table; the instance operator can retune it.
- **The shop's integrity depends on the adapter reporting honest state.** A server-authoritative adapter (Rust; Minecraft after [Roadmap](Roadmap) Phase 1.5) can enforce that. A purely client-embedded adapter (Stardew; Fallout 4; Minecraft's own Phase 1 singleplayer mode) trusts whatever the client reports, which is exploitable — see [Decisions](Decisions) #17 and #24. A vault trusts any client linked to it, so give accounts only to people you would trust with that. Worth knowing before assuming every game's shop is equally trustworthy at real economic scale.

### Minecraft's shipped default table (Phase 1)

Minecraft ships **161 resource listings** out of the box: ores and ingots, crops and food, mob drops, common building blocks, and a set of rare items (nether stars, totems, dragon items, netherite blocks). It excludes tools, weapons, and armor, per the rule above. The prices come from a table the maintainer built by slimming a public Minecraft item-value spreadsheet down to the items wanted and re-tuning it — the source is checked in as `docs/economy/initial-economy-table.csv`. Sell prices run from **1 coin** (basalt, tuff) to about **160,000** (a netherite block); the buy price is between **2×** and **8×** the sell price, typically about **2.3×**. Since `v0.2.1`, potatoes, beetroot and carrots cost 10× to 16× their sell price to buy, and wheat also costs more (see [the crop prices below](#stardew-valleys-default-table)). Two invariants hold for every listing and are enforced by both the admin API and the database: **the buy price is always higher than the sell price**, and **neither is ever negative**.

Each item's `tier` (its 1–10 rarity band, see [Architecture](Architecture)'s `GameItemMapping`) is derived from its sell price by one documented rule — `tier = clamp(floor(2 × ln(sellPrice)), 1, 10)` — so a more valuable resource always sits in an equal-or-higher tier. Tools, weapons, and armor are tiered separately, by Minecraft's real tech ladder.

**These numbers are a starting point, not a balanced economy.** They were tuned by hand and have not yet been play-tested at scale; expect them to move. An operator can retune any of it from the [Admin Dashboard](Admin-Dashboard) without a code change. (Upgrades are careful not to overwrite that: the migration that aligned the original eleven items with this table only touches rows still at their old shipped defaults.)

### Stardew Valley's default table

Seven crops, normal quality only. The [Stardew mod](Stardew-Adapter) in `v0.3.0` sells and delivers them. It is an early test build, and nobody has yet spent coins across the two games. An operator can change the prices on the admin page.

Since `v0.2.1`, crops are priced by how long they take to grow ([method](https://github.com/nate-griff/MMO-CPG/blob/main/docs/economy/crop-pricing.md)). Each pair is sell / buy.

| Crop | Stardew in `v0.2.0` | Stardew since `v0.2.1` | Minecraft in `v0.2.0` | Minecraft since `v0.2.1` |
|---|---|---|---|---|
| Parsnip | 2 / 6 | 18 / 36 | none | none |
| Potato | 2 / 6 | 16 / 32 | 2 / 6 | 2 / 32 |
| Beetroot | 2 / 6 | 11 / 22 | 2 / 6 | 2 / 22 |
| Carrot | 3 / 8 | 15 / 30 | 3 / 8 | 3 / 30 |
| Cauliflower | 6 / 16 | 53 / 106 | none | none |
| Wheat | 13 / 28 | 31 / 62 | 13 / 28 | 13 / 62 |
| Pumpkin | 120 / 360 | 120 / 360 | 120 / 360 | 120 / 360 |

On upgrade, a crop you have edited, added or removed in any game keeps its old prices in every game.

## Auction house (long-term, unscheduled)

Not on any committed milestone yet — a [Roadmap](Roadmap) Phase 6 backlog item, revisited once the resource shop pattern is proven and a few games' worth of interesting non-resource items exist to make a market worth having.

For **non-resource items** — weapons, armor, tools, and other utility/equipment items, the shop's explicit exclusions above. Player-driven, modeled on Hypixel Skyblock's auction house as the reference (a proven, well-understood design for this exact kind of item marketplace):

- A seller lists an item for a fixed duration. The item leaves their live in-game account immediately and sits in **escrow** — it isn't usable by anyone (including the seller) while the auction is open, which keeps the same anti-duplication guarantee [Architecture](Architecture)'s checkout flow relies on elsewhere.
- Other players bid in coins; highest bid wins at auction close.
- Starting an auction costs a fee (deters spam/low-effort listings), likely scaled to the item's starting bid or buy-it-now price, again per the Hypixel Skyblock reference.
- The winner claims the item into their vault as a normal `Stored` `CanonicalItem` — from there, ordinary checkout mechanics apply, no special-cased "auctioned item" state.
- The seller receives the winning bid in coins, minus the listing fee already paid.

Open questions (fee structure, duration options, minimum bid increments, buy-it-now support) are tracked in [Decisions](Decisions) once this phase is actually scheduled.

## Relationship to citizenship tiers

[Games](Games) defines First/Second/Third-class citizenship criteria. The resource shop (a curated, balanced sell list) is part of what First and Second-class citizenship require; a bare currency conversion (no shop, no item transfer, just "cash out on exit") is the minimum bar for Third-class. See [Games](Games) for the full framework.
