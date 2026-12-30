# MMO CPG — Roadmap

Phased, not dated: sequence matters more than deadlines. Half-numbered phases were added later, so existing numbers never change.

**Where things stand (2026-12-30):** Phases 0 to 1.6 are done. Phase 2 (Stardew Valley) has an early test build. A real public server and spending coins across two games are [postponed](#postponed). The [milestones](https://github.com/nate-griff/MMO-CPG/milestones) hold the issues.

## ✅ Phase 0 — Foundation

Repo, vault service (Discord login, SQLite, `docker-compose.yml`), core item schemas and a minimal dashboard ([design](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-07-30-phase0-implementation-design.md)).

## ✅ Phase 0.5 — Vault economy

Wallet, slot limits, buying slots with coins, and the first admin backend ([Economy](Economy)).

## ✅ Phase 1 — Minecraft: vault round trip

Released as [v0.1.2](https://github.com/nate-griff/MMO-CPG/releases/tag/v0.1.2): a Fabric client mod with import, checkout and claim, a 161-item resource shop, crash safety for claims, and the [Admin Dashboard](Admin-Dashboard). Singleplayer is enough. See [Known limitations](Minecraft-Adapter#known-limitations).

## Phase 1.1 — Adapter requirements

Documentation only: one checklist for every future adapter, so choices are not made again per game.

**Status:** the [requirements](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-adapter-requirements-design.md) are merged ([PR #126](https://github.com/nate-griff/MMO-CPG/pull/126)). The Minecraft gap audit ([#55](https://github.com/nate-griff/MMO-CPG/issues/55)) is done.

## Phase 1.5 — Minecraft: server-side vault deployment

**Status:** released in [v0.2.0](https://github.com/nate-griff/MMO-CPG/releases/tag/v0.2.0) ([design](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-phase1.5-server-design.md), [server setup](https://github.com/nate-griff/MMO-CPG/blob/main/docs/minecraft-server.md)).

The same jar runs on a Fabric server. The server changes inventories itself after checking with the vault, so players need no `op` and their own game is no longer trusted. This is the recommended way to run Minecraft with a shared economy, but it is not hardened for a public or untrusted server ([Decisions](Decisions) #17, #23 to #25, #38).

An automated test runs a real client against a dedicated server over plain `http://` with the account check off. Real accounts, HTTPS, several players and a person looking at the screens are untried.

## ✅ Phase 1.6 — Sign-in, shared items and hardening

Released in [v0.4.2](https://github.com/nate-griff/MMO-CPG/releases/tag/v0.4.2): sign-in with Discord, passkeys or both; one shared item list; a hardening review with a [threat model](https://github.com/nate-griff/MMO-CPG/blob/main/docs/threat-model.md); Minecraft 26.4. Unmodded clients moved to Phase 2.5.

## Phase 2 — Stardew Valley: first cross-game demo

A singleplayer SMAPI mod with no hosting needed. The first version sells crops and buys goods; no Stardew items are stored, and only coins cross ([Decisions](Decisions) #30 to #37, #40).

**Status:** an early test build of the [mod](Stardew-Adapter) shipped in `v0.3.0` ([design](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-stardew-adapter-design.md)). The vault and dashboard work it needed shipped in `v0.2.0`.

**Done when:** you sell an ore in Minecraft and spend the coins in Stardew's shop.

## Phase 2.5 — Minecraft: server plugin

Runs alongside Phase 2. One dual server for vanilla and modded players: vanilla players get a vault command and a native screen, modded players keep the client mod's richer screen. The first step is proving the client mod can talk to a Paper plugin.

**Done when:** both kinds of player use the vault on one server.

## Phase 3 — Terraria

A server-side adapter on TShock. Starts once Stardew Valley works well.

**Done when:** coins move to and from a Terraria server.

## Phase 4 — Open to others

Self-hosting (Cloudflare first-party, Docker too), backups, crash recovery, moderation and economy tuning. Parts of this have shipped already.

**Done when:** someone else can host it without asking questions.

## Phase 4.5 — Community hosting

Volunteer and always-on game servers behind one vault, their standards, and many servers that sleep when idle ([Decisions](Decisions) #12, G and H).

**Done when:** a community member can host an official server without exposing their address.

## Phase 5 — Rust

A server plugin with a resource shop. Tests the server model under PvP, and import rules that block weapons and explosives at the farm-game border.

**Done when:** coins earned in another game buy building materials on a Rust server.

## Phase 6 — Subnautica

A singleplayer adapter with a shop.

**Done when:** coins move to and from a Subnautica save without copying items on reload.

## Phase 7 — Fallout 4

A singleplayer adapter with a shop and coins-to-caps conversion, meant to find where the item schema breaks.

**Done when:** coins from another game buy materials or caps, with quest and faction items excluded.

## Phase 8 — Dune: Awakening

Single player and self-hosted only, without BattlEye.

**Done when:** items can be added and removed safely and coins move both ways.

## Postponed

A real server and spending coins across games have no date.

**Done when:** you sell in one game and buy in the other on released builds.

## Later, unscheduled

Item transfer, the [auction house](Economy#auction-house-unscheduled), avatar portability, a first-person hub client, federation, account merging and [other games](Games).

## Not planned

Real-time sync, games with no standalone or self-hostable form, and blockchain or NFTs.
