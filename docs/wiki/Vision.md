# MMO CPG — Vision

## The pitch

Independently developed games are islands. Your Minecraft diamonds, Fallout caps and Skyrim loot mean nothing outside the game you earned them in. MMO CPG is a mod-based interoperability layer that lets a player's items move between participating games, either directly or as a shared currency ([Economy](Economy)).

It is not a new game or a single studio's product. It is a protocol plus a set of mods, so no original developer's cooperation is required.

## The selling point

Every game has parts you love and parts you tolerate. MMO CPG lets you **choose which grind you do** and carry the payoff elsewhere:

- Hate PvP but want caps in Fallout? Mine in Minecraft, then cash out.
- Love Dune: Awakening's base-building but not its combat? Gather materials in a game you enjoy, then build.
- Prefer FPS combat to melee? Clear dungeons your way and let a Skyrim character benefit.

This deliberately breaks each game's internal balance. The platform optimizes for player enjoyment across many games, not for any one game's design.

## The layers

This is the goal. Today only coins cross between games; items go back into the game they came from.

1. **Vault.** Holds a player's whole cross-game collection. Only what is checked out into a live session is usable in a game, so an item never exists in two places. See the [item custody rules](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-item-custody-rules-design.md).
2. **Coins.** Sell resources in one game, spend the coins in another. **Coins come first**, because they take far less work per game than item translation.
3. **Canonical items.** Items are stored in a normalized form (category, tier, material and so on), not as "Minecraft items".
4. **Import rules and translation.** Each game has rules for what it accepts (a fantasy sword can enter Minecraft, an assault rifle cannot) and one reviewed table into a shared item list. Basic rules and the shared item list exist; the translation tables are not built. A new game adds one table, not one per existing game ([Decisions](Decisions) #20).
5. **Portable avatar** (later). One identity and appearance across games.

## What is actually unsolved

Portable avatars (Ready Player Me, VRM) and cross-server inventory movement (OpenSimulator's Hypergrid) already exist. The unsolved part is **translation and governance**: knowing what an item means and what is allowed to cross a boundary. That is where the design effort goes.

## Non-goals

- No blockchain or NFTs. The vault database is the only record of ownership.
- No support for games without broad modding and a real item system.
- No real-time transfer. Items move at checkout, not mid-session.
