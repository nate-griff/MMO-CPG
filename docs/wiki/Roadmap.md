# MMO CPG — Roadmap

Phased, not dated: sequence matters more than deadlines. Half-numbered phases were added later, so existing numbers never change.

**Where things stand (2026-12-29):** the newest release is [v0.3.0](https://github.com/nate-griff/MMO-CPG/releases/tag/v0.3.0). Phases 0 to 1.5 are done, except the Minecraft gap audit from 1.1. Phase 2 (Stardew Valley) has an early test build; nobody has yet spent coins across the two games.

## ✅ Phase 0 — Foundation

Repo, vault service (Discord login, SQLite, `docker-compose.yml`), core item schemas and a minimal dashboard ([design](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-07-30-phase0-implementation-design.md)).

## ✅ Phase 0.5 — Vault economy

Wallet, slot limits, buying slots with coins, and the first admin backend ([Economy](Economy)).

## ✅ Phase 1 — Minecraft: vault round trip

Released as [v0.1.2](https://github.com/nate-griff/MMO-CPG/releases/tag/v0.1.2): a Fabric client mod with import, checkout and claim, a 161-item resource shop, crash safety for claims, and the [Admin Dashboard](Admin-Dashboard). Singleplayer is enough. See [Known limitations](Minecraft-Adapter#known-limitations).

## Phase 1.1 — Adapter requirements

Documentation only: one checklist for every future adapter, so choices are not made again per game.

**Status:** the [requirements](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-adapter-requirements-design.md) are merged ([PR #126](https://github.com/nate-griff/MMO-CPG/pull/126)). The Minecraft gap audit is filed as [#55](https://github.com/nate-griff/MMO-CPG/issues/55) and not yet done.

## Phase 1.5 — Minecraft: server-side vault deployment

**Status:** released in [v0.2.0](https://github.com/nate-griff/MMO-CPG/releases/tag/v0.2.0) ([design](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-phase1.5-server-design.md), [server setup](https://github.com/nate-griff/MMO-CPG/blob/main/docs/minecraft-server.md)).

The same jar runs on a Fabric server. The server changes inventories itself after checking with the vault, so players need no `op` and their own game is no longer trusted. This is the recommended way to run Minecraft with a shared economy, but it is not hardened for a public or untrusted server ([Decisions](Decisions) #17, #23 to #25, #38).

An automated test runs a real client against a dedicated server over plain `http://` with the account check off. Real accounts, HTTPS, several players and a person looking at the screens are untried.

## Phase 1.6 — Minecraft: unmodded clients

Let a vanilla client join a Phase 1.5 server, link with a chat command, check its balance and use the shop, through a chest screen or chat commands. Both choices are open ([Decisions](Decisions) K and L). Full item import and checkout stay with the mod.

**Done when:** a vanilla player can link, check their balance and sell an item on the server.

## Phase 2 — Stardew Valley: first cross-game demo

A singleplayer SMAPI mod with no hosting needed. The first version sells crops and buys goods; no Stardew items are stored, and only coins cross ([Decisions](Decisions) #30 to #37, #40).

**Status:** an early test build of the [mod](Stardew-Adapter) shipped in `v0.3.0` ([design](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-stardew-adapter-design.md)). The vault and dashboard work it needed shipped in `v0.2.0`.

**Done when:** you sell an ore in Minecraft and spend the coins in Stardew's shop.

## Phase 3 — Rust: first server-only game

An Oxide or Carbon plugin with a resource shop. Tests the server model under PvP, and import rules that block weapons and explosives at the farm-game border.

**Done when:** coins earned in Minecraft or Stardew buy things you can build with on a Rust server.

## Phase 4 — Fallout 4: heavy-RPG stress test

A singleplayer F4SE / Creation Kit adapter, meant to find where the item schema breaks. Adds a shop and coins-to-caps conversion.

**Done when:** Minecraft coins buy Fallout 4 materials or caps, with quest and faction items excluded.

## Phase 5 — Hardening

Harden crash recovery with real server data, write self-hosting docs for a stranger, and start a community Discord. (The repo is already public.)

**Done when:** someone else can self-host and run an adapter without asking a question.

## Phase 5.5 — Community hosting

Let volunteers run official game servers against the one official vault: a packaged server, a proxy that hides the host's IP, community standards and attribution by Discord identity ([Decisions](Decisions) #12, G and H).

## Phase 6 — Expansion

As many games as reasonably possible ([Games](Games)). Also here: the [auction house](Economy#auction-house-unscheduled), a first-person hub client (very long term), avatar portability, and federation if communities want it.

## Not planned

Real-time sync, games with no standalone or self-hostable form, and blockchain or NFTs.
