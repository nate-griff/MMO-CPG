# Cross-game translation: design notes

Date: 2026-12-28

**Status:** the choices under [Agreed](#agreed) were made by the maintainer. Everything under [Proposed](#proposed) is a design proposal that has not been approved. Schema and checkout changes still start with a design issue (see `AGENTS.md`, workflow rule 1).

## Agreed

1. **One shared item list** that every game maps to, not a translation table for each pair of games.
2. **Nothing is lost on a round trip.** An item's game-specific characteristics, such as enchantments, are kept, so an item that visits another game and comes back is still the same item.
3. **Coins first.** The main way value moves between games is selling resources in one game and spending the coins in another.
4. **Item-to-item transfer comes later**, possibly with translation tables.

## Where the code is today

| Area | Today |
|---|---|
| Item list | `item_types` is the shared list of (category, subcategory, material). Each game's `game_item_mappings` rows point into it, adding the native id and base tier, with one native id per entry per game |
| Identity | A claim marks the vault row `Consumed`, and a later import creates a new row. Nothing follows an item across a trip |
| Characteristics kept | Enchantments (`enchant:<id>:<level>`, the item's real levels) and durability |
| Characteristics dropped | Custom names, lore, armour trims, other item components, and the namespace of modded enchantments |
| Shop | Prices are per (game, subcategory). A game sells only vault items that came from it. A subcategory has one category in the shared list, and prices are checked across games by it |
| Import rules | Only category and maximum tier are checked |

The wiki's Architecture page already describes per-game import rules with a translation field. The field exists in the schema, but nothing reads it.

## Proposed

### Shared item list

Built ([#197](https://github.com/nate-griff/MMO-CPG/issues/197)):

- The vault owns one list of item names (category, subcategory, material). Each game's catalog row points at one entry. Base tier and durability stay with the game's row, because one resource sits at different tiers in different games.
- A save on the admin site adds names the list lacks. It refuses a name that differs only in case, spacing or punctuation from a listed one, and a subcategory under a second category.
- A name leaves the list once no catalog, price or vault item uses it.

Not built: several native ids pointing at one entry. A claim would need a rule for which one to give back.

### Keeping characteristics

- **Shared fields** the vault understands: type, tier, condition.
- **One saved copy, from the item's originating game,** of its full native state. The vault treats it as opaque, limits its size, and returns it only to that game. Other games never change it. Their versions are built from the record and that game's table, and discarded when the item returns.
- **Identity survives a trip.** Instead of `Consumed`, a claimed item becomes "out in game X". The adapter stamps the native item with the vault id and a one-time code (custom item data in Minecraft, `modData` in Stardew Valley). Importing it again uses up the code and returns the same record. A reused code never returns the saved copy.
- **Stacked goods cannot carry a stamp.** They are one-way: used up on claim, and created again on import.
- **Losses carry home.** Wear, use and destruction abroad apply to the record. On return from the originating game, the item's current state replaces the saved copy.
- **Trust.** A client-side adapter can forge whatever it sends. Record what vouched for each item and coin. Decided since: a vault trusts its own linked clients and servers, so nothing acts on the record; nothing from another vault is trusted until federation ([Phase 1.5 design](2026-12-28-phase1.5-server-design.md#trust)).

### Coins

- A price list per game, keyed by shared item type.
- Across all games, the lowest buy price of a type must be higher than its highest sell price. Otherwise a player can buy in one game and sell in another without end. The admin save should reject a price that breaks this.
- Buying, crafting or trading inside a game must not turn bought goods into a higher sale. Among the seeded Minecraft prices, the rocket recipe loop is closed, but trading bought goods to villagers for emeralds may still pay.

### Item-to-item, later

An item arriving back in its originating game uses the saved copy. In any other game, use in order: the same type, a neighbour the catalog lists, and otherwise refuse before checkout with a reason. Never round a tier up.

## Open questions

1. Should upgrades gained in another game be carried home later? For now they are not kept.
2. ~~Can coins earned in a client-side game be spent on a shared server?~~ Decided: yes, on a server using the same vault.
3. Mojang's Usage Guidelines limit moving server currency between servers. See [issue #120](https://github.com/nate-griff/MMO-CPG/issues/120); settle it before hosting a public server.
