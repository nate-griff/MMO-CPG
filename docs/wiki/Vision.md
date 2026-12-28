# MMO CPG — Vision

*(working title: "MMO CPG" — a Cross-Platform Game layer, riffing on "MMORPG." Rename whenever a better name shows up.)*

## The pitch

Independently-developed games are islands. Your Minecraft diamonds, your Fallout caps, your Skyrim loot — none of it means anything outside the game it was earned in, and none of the *time* you spent earning it travels with you. MMO CPG is a mod-based interoperability layer that lets a player's items — directly, or abstracted into a shared vault currency (see [Economy](Economy)) — and eventually avatar, move between participating games, translated into whatever form makes sense in the destination game.

It is not a new game. It is not a single studio's product. It's a protocol plus a set of community-maintained mods, so no original developer's cooperation is required (although first party integration would be a dream).

## The actual selling point

Every game has parts you love and parts you tolerate. MMO CPG lets you **choose which grind you do**, and carries the payoff everywhere else:

- Hate PvP but want caps in Fallout? Go mine in Minecraft for a few hours instead, then cash out.
- Love Dune: Awakening's base-building but hate its combat? Gather materials in a game whose combat you enjoy, then bring them home to build.
- Prefer FPS combat to melee? Clear dungeons your way, and let a Skyrim character benefit from the loot.

This deliberately breaks each game's internal balance. That's the point — the platform optimizes for *player enjoyment across a portfolio of games*, not for any single game's design integrity.

## The four layers

1. **Portable avatar** *(later, not required for MVP)* — one identity/appearance usable across connected games.
2. **Canonical item representation** — items are stored as a normalized form (category, tier, material, element, stats on a 0–1 scale) rather than as "Minecraft items" or "Skyrim items." The vault works out each destination game's native equivalent from that form, and the adapter gives exactly what the vault names.
3. **Category-based import rules** — each destination game's adapter decides what it accepts (a fantasy sword can enter Minecraft; an assault rifle can't), rather than a hand-maintained 1:1 translation table per item per game pair. Each game has one reviewed table into a shared item list ([Decisions](Decisions) #20), so adding a game means one new table, not one per existing game.
4. **The vault** — custody system holding a player's full cross-game collection. Only what's explicitly checked out into a live session is "hot" in any given game, so an item is never meant to exist in two places at once. The [item custody rules](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-item-custody-rules-design.md) spell this out, and list where the code doesn't meet them yet.
5. **Vault currency** — a shared unit of account (vault coins) that lets value cross games without requiring a native item-to-item translation for everything. Sell an allowlisted resource in one game for coins, then spend or convert those coins in another — see [Economy](Economy). This is **not** a later add-on: coins come first. The vault currency ships early in the [Roadmap](Roadmap) (Phase 0.5), and item-to-item transfer (layers 2-3 above) comes later, with its own design, because abstracting value into a shared currency is a meaningfully smaller lift per game than making every item natively portable.

Adapters are mods maintained by (eventually) their own per-game communities, not rewrites of the games themselves.

## What's actually unsolved here

Portable identity (Ready Player Me, VRM) and generic cross-server inventory movement (OpenSimulator's Hypergrid) already exist and are solved problems — don't rebuild them. What nobody has built is the **semantic translation + governance layer**: meaning-aware item categorization and the rules for what's allowed to cross a boundary. That's layers 2 and 3 above, and that's where this project's actual design effort should go.

## Non-goals (for now)

- No blockchain and no NFTs. The vault database is the only record of ownership.
- No requirement to support closed, non-moddable, or non-inventory-based games. Broad modding support and an explicit item/inventory system are hard requirements for a game to be a candidate at all.
- No requirement for real-time, sub-second item transfer. Items move at "checkout" time, not mid-session.
- Avatar portability is explicitly deferred past MVP — see [Roadmap](Roadmap). The vault currency itself is **not** deferred (see layer 5 above and [Economy](Economy)); only the exact per-game exchange rates and prices are, since those need real category/tier data from early adapters before they can be balanced sensibly.

## First target

Minecraft is the confirmed anchor game (mature Fabric/Forge modding, trivial self-hosted dedicated servers, well-understood item/inventory model). Stardew Valley is the second game (Phase 2), followed by Rust and Fallout 4 ([Decisions](Decisions) #6).
