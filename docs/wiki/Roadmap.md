# MMO CPG — Roadmap

Phased, not dated — this is a solo/hobby project at MVP stage, so sequence matters more than deadlines. Each phase should produce something concretely demonstrable before moving on. Game sequencing is locked (see [Decisions](Decisions) #6 and [Games](Games)); everything not yet scheduled is a "when," not an "if." Half-numbered phases (0.5, 5.5) are later insertions between originally-planned phases — they don't renumber anything, so existing phase numbers stay stable references.

**Where things stand (2026-12-29):** The newest release is [v0.3.0](https://github.com/nate-griff/MMO-CPG/releases/tag/v0.3.0), which includes Phase 1, Phase 1.5 and an early test build of the Stardew Valley mod. The [Phase 1.1](#phase-11--formalizing-adapter-technical-requirements) requirements document is written and merged. [Phase 1.5](#phase-15--minecraft-server-side-vault-deployment) is released. [Phase 2](#phase-2--stardew-valley-first-real-interop-demo), the Stardew Valley adapter, is not finished: nobody has yet spent coins across the two games.

## ✅ Phase 0 — Foundation

See [docs/superpowers/specs/2026-07-30-phase0-implementation-design.md](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-07-30-phase0-implementation-design.md) in the repo for the concrete build design (stack, repo layout, API surface, issue mapping).

- GitHub repo (solo dev; private at first, public since 2026-12-28), with milestones/labels/project board/issue templates/wiki/branch protection set up ahead of time.
- Vault service skeleton: Discord OAuth login, empty player/item tables, SQLite storage, `docker-compose.yml`.
- `CanonicalItem` and `ImportRule` schemas implemented (see [Architecture](Architecture)), even with no adapters using them yet.
- Minimal web dashboard: login, empty "your items" view.

**Done when:** you can log in with Discord and see an empty vault, self-hosted from a fresh clone with no manual steps beyond filling in one `.env`.

## ✅ Phase 0.5 — Vault Economy Foundation

See [Economy](Economy) for the full design; this is deliberately scoped narrowly, ahead of any game touching real items, so Phase 1 already has coins to sell into.

- `Wallet` (coin balance) and `VaultCapacity` (slot limit) added to the vault schema (see [Architecture](Architecture)).
- Vault slot capacity enforced against `CanonicalItem` storage — the empty vault from Phase 0 now has a real, finite size.
- Slot-expansion purchase flow: spend coins to raise `VaultCapacity.slots`, following the exponential pricing curve in [Economy](Economy) (see [Decisions](Decisions) #15).
- Dashboard shows coin balance and vault capacity (used/total slots).
- **Admin Backend:** a separate service/port from the player-facing vault, gated by a Discord-user-ID allowlist in `.env` (`ADMIN_DISCORD_IDS`), where an instance operator sets `EconomyConfig` (starting slots, band size, cost curve, max slots) instead of it being hardcoded — see [Architecture](Architecture)'s Admin Backend section. (In Phase 1 this surface was later given its own origin and login — [Decisions](Decisions) #18.) This is the foundation the per-game shop admin tooling in Phases 1-4 builds on.
- No cross-game conversion yet — that needs a second game's currency to convert into, which doesn't exist until Phase 2. This phase is purely the ledger + capacity mechanism.

**Done when:** you can see your coin balance and vault slot usage in the dashboard, spend coins to buy more slots, and — separately, from an admin account on the admin port — change the slot pricing curve and see it take effect, self-hosted with no manual steps beyond Phase 0's existing `.env`.

## ✅ Phase 1 — Minecraft: vault round-trip (anchor game)

**Status:** released as [v0.1.2](https://github.com/nate-griff/MMO-CPG/releases/tag/v0.1.2) on 2026-12-28. An automated in-game test passed on the released code; it doesn't cover Discord login or a singleplayer claim. Later fixes shipped in `v0.2.0`. See [Known limitations](Minecraft-Adapter#known-limitations) for what Phase 1 ships with.

- Fabric mod for Minecraft that can push a player's in-game inventory into canonical form and pull it back out. **Singleplayer is sufficient** — no dedicated server needed yet; the mod talks to the vault directly from your own world. This mode trusts the client's reported state, which is fine for proving the schema and for a genuinely solo/local instance, but not for a deployment connected to a real shared economy — see Phase 1.5, right below.
- Prove the category/tier/material schema actually holds up against real Minecraft items before a second game is involved — this is the highest-risk assumption in the whole design, so validate it against one game first.
- Web dashboard shows real items with real categories.
- **Minecraft resource shop:** a curated allowlist of ores/building blocks can be sold for vault coins (and bought back at a worse rate) using the Phase 0.5 `Wallet` — see [Economy](Economy) for the shop rules. This is what gets Minecraft its first real shot at [Games](Games)' first-class citizenship, not just the item round-trip alone. The adapter ships a default table of 161 `ShopListing` rows; an operator can retune them through the Admin Backend.
- **Admin dashboard (built in this phase):** the Phase 0.5 Admin Backend grew a real operator UI — a separate origin with its own login — for editing the economy config, the item catalog (`GameItemMapping`), and the shop listings. See [Admin Dashboard](Admin-Dashboard) and [Decisions](Decisions) #18.
- **Crash-safety for the claim flow:** the mod remembers an in-flight claim across a crash or restart so it can never hand a session's items out twice, and the vault's abandon sweeper locks or releases stranded sessions — see [Architecture](Architecture) §4. Admins can return or discard `Locked` items, which is the recovery design for now ([Decisions](Decisions) #28).

**Done when:** you can hold a diamond sword in Minecraft, have it appear correctly categorized in the web dashboard, pull it back into a fresh Minecraft world, and sell a stack of an allowlisted ore for coins.

## Phase 1.1 — Formalizing adapter technical requirements

Half-numbered insertion (see the note at the top of this page) between Phase 1 and Phase 1.5, added once Phase 1's real bug history made clear that decisions like transport and hosting, crash-safe saving and threading were being made ad hoc per adapter. Documentation only; no structural fixes land in this phase.

**Status:** the requirements are written and merged ([PR #126](https://github.com/nate-griff/MMO-CPG/pull/126)). The Minecraft gap audit is filed as [#55](https://github.com/nate-griff/MMO-CPG/issues/55) and not yet carried out.

- One [adapter requirements](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-adapter-requirements-design.md) document: the vault contract, networking and hosting, crash safety, threading, sign-in and linking, platform robustness, the [citizenship tiers](Games#citizenship-tiers), how to add a game, and the vault work still needed.
- An audit issue cataloging every place Minecraft's own Phase 1 implementation currently falls short of the finished checklist (e.g. today's hard-pinned HTTP/1.1 client). Cataloging only — filed as a punch list, not fixed here; fixes land as ordinary Phase 1/1.5 issues afterward.

**Done when:** the requirements documentation is written and merged, and the Minecraft gap-audit issue exists. Phase 2 (Stardew Valley) is built against that checklist from day one instead of rediscovering Phase 1's lessons.

## Phase 1.5 — Minecraft: server-side vault deployment

May run alongside Phase 1.1.

**Status:** released in [v0.2.0](https://github.com/nate-griff/MMO-CPG/releases/tag/v0.2.0) on 2026-12-28 ([design](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-phase1.5-server-design.md), [server setup](https://github.com/nate-griff/MMO-CPG/blob/main/docs/minecraft-server.md)). A game server has its own credential and each player approves the link once; safe retries for imports and trades ([#104](https://github.com/nate-griff/MMO-CPG/issues/104)) are in; a vault trusts imports and sales from any linked client or approved server; client and server ship as one jar ([Decisions](Decisions) #23 to #25, #38, #39). An automated test runs a real game client against a dedicated server and vault. That test uses plain `http://` with the account check off. It has not been tried with real Minecraft accounts, a vault over real HTTPS, several players at once, or with a person looking at the new screens ([PR #156](https://github.com/nate-griff/MMO-CPG/pull/156)).

Fabric **server-side** mod (in the same jar as the client mod) for a self-hosted Minecraft dedicated server, making the existing Phase 1 client mod server-authoritative instead of client-trusted. This closes a trust gap Phase 1's singleplayer mode can't: nothing stops a player on their own singleplayer world from switching to creative mode, self-granting a stack of diamond blocks, and selling them through the Phase 1 shop, because a purely client-embedded integration has no way to verify the state it's reporting is honest. A live, server-authoritative instance fixes that — the server is the source of truth for what a player actually has, not the client.

- **Scoped to the existing (modded) client mod only.** Rescoped from an earlier "dual client, one server" plan once Phase 1 shipped a much richer client-mod UI than existed when that was first sketched — see Phase 1.6, right below, for the unmodded-client tier that was split out. This phase is a hardening pass on the client that already exists.
- **Replaces `/give`/`/item replace` with a vault-validated network protocol**, not just a live server to point the same commands at. Phase 1's claim/import/sell flow dispatches those as vanilla commands, which inherit vanilla's own permission-level-2 gate (cheats enabled in singleplayer, `op` on a server) — so simply running the client mod against a live server would still require every player to have `op`, which defeats the point of this phase entirely (an op'd player is exactly as free to self-grant as a creative-mode singleplayer world). A server-side mod entrypoint's own custom network channel carries no such gate: the server mod validates a request against the vault itself, then mutates the connected player's inventory directly, without going through the command dispatcher at all. The protocol is described in the [design](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-phase1.5-server-design.md).
- Exercises the server-side adapter deployment mode from [Architecture](Architecture) for Minecraft specifically, ahead of Rust (Phase 3) — see Phase 3 below for how that changes what Rust's phase is actually proving.
- This is the **canonical, recommended production deployment** for Minecraft. It is not yet hardened for a public or untrusted server. Phase 1's singleplayer mode stays valid for schema-proving and genuinely solo/local use, but any Minecraft server actually connected to a shared, multi-player economy should run this instead — see [Decisions](Decisions) #17.
- Repo layout: one jar built from `adapters/minecraft` holds both the client and server mod ([Decisions](Decisions) #38). `adapters/minecraft-server/plugin/` is reserved for a possible future Paper/Spigot implementation of the same protocol, for operators unwilling to run Fabric server-side; it is not built in this phase and does not exist yet.

**Done when:** a player running the Phase 1 client mod can link, import, checkout/claim, and buy/sell against a live, self-hosted dedicated server running this phase's server mod — with no `op`/permission-level-2 requirement — and the vault, not the client, is the source of truth for what actually happened. A vanilla/unmodded client still can't use the vault at all until Phase 1.6 lands — an accepted, explicit gap for this phase.

## Phase 1.6 — Minecraft: unmodded client support

Split out from the original Phase 1.5 scope once Phase 1.5 was rescoped to modded-client-only hardening (see above) — Phase 1 shipped a much richer client-mod UI (My Vault / Import / Checkout / Shop / coin HUD) than existed when "dual client tiers" was first sketched, making a full vanilla-client-equivalent UI a substantially bigger, separable lift than folding it into Phase 1.5.

- **Unmodded client, same server.** A vanilla (unmodded) client can join a Phase 1.5 server and interact with their vault through an in-game interface — a chest-based GUI (the common pattern on Paper/Spigot shop plugins, reimplemented for Fabric) and/or chat commands; exact choice open, see [Decisions](Decisions) #L. A modded client (running the Phase 1 client mod) keeps using the full first-class native vault UI from Phase 1.5.
- **Account linking.** A vanilla client has no OAuth capability of its own, so a joining player needs some way to link their Minecraft session to their Discord-authenticated vault player — likely a `/vault link` chat command onto Phase 1's existing device-link flow. Open design question, see [Decisions](Decisions) #K.
- Depends on Phase 1.5's server mod and its vault-validated protocol already existing — this phase is a second UI surface on top of that, not a new inventory-mutation mechanism.
- Scoped to balance-checking and the curated resource shop, matching what a vanilla client can meaningfully do without the modded client's full item-browsing UI — not the entire Import/Checkout item round-trip.

**Done when:** a vanilla Minecraft client can join the server, link their account via chat command, and check their vault balance or sell an allowlisted item through the chest/chat interface — against the same live, server-authoritative vault state a modded client on the same server uses.

## Phase 2 — Stardew Valley: first real interop demo

**Status:** an early test build of the [mod](Stardew-Adapter) is released in [v0.3.0](https://github.com/nate-griff/MMO-CPG/releases/tag/v0.3.0) ([design](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-stardew-adapter-design.md)). It can link to a vault, sell crops, and order what you bought as a parcel that arrives after you sleep. Selling, buying and delivery have been tried by hand in the game, with the menu the new Vault tab replaced; much else has not. Nobody has tried selling in one real game and buying in the other.

- SMAPI mod for Stardew Valley. Client-embedded adapter, singleplayer save, zero hosting required — this is deliberately the lowest-friction second integration, to prove the vault + translation loop end-to-end before adding any server-side complexity.
- The first version sells crops and buys goods. No Stardew items are stored yet, and coins are what cross between the games ([Decisions](Decisions) #30).
- Stardew's adapter is client-only, and its vault trusts it like any linked client, so give accounts only to people you would trust with that ([Decisions](Decisions) #24).
- The [vault and dashboard work](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-stardew-adapter-design.md#vault-and-dashboard-work) the design lists is released in `v0.2.0`: safe retries, keeping each game's goods to that game, one price check across games, Stardew's catalog and prices, a game picker on the dashboard and links tied to one game.
- Buying runs the checkout flow: buy with coins, order the delivery in game, and open the parcel once the vault has recorded it. Purchases arrive the next morning.
- **Stardew resource shop:** a short list of base crops, normal quality only, paid when the player sleeps. Same buy and sell rules as Minecraft's shop, same Admin Backend for retuning prices. With two games sharing one coin ledger, this is the first point where "sell in one game, spend in another" is demonstrable end to end.
- Real-game tests run on a private machine with the maintainer's own copy ([Decisions](Decisions) #37).

**Done when:** you sell an ore in Minecraft and spend the resulting coins in Stardew's shop. This is the "it actually works" milestone — the demo you'd show someone to explain the whole idea in 30 seconds. Moving items themselves between games comes after coins, with its own design.

## Phase 3 — Rust: first server-side adapter

- Oxide or Carbon plugin for Rust, running on a self-hosted dedicated server — the first adapter for a game with **no singleplayer option at all**, so server-side deployment isn't a choice here, it's the only option. Minecraft's Phase 1.5 already proved the server-side deployment mode itself; this phase's distinguishing test is a genuinely different persistent-server environment (PvP/combat-flavored, not Minecraft's calmer default ruleset) rather than being first to try it.
- Extend `ImportRule` sets to a third, much more combat/PvP-flavored item pool (weapons and explosives get blocked at the fantasy/farm-game border — a real test of the category rules doing their job, not a degenerate case where everything passes).
- Continue validating the heartbeat/reconcile flow against a live, persistent server process (first exercised in Phase 1.5) — crash/abandon-session handling (the `Locked` state in [Architecture](Architecture)) gets tested again here, this time under real PvP/combat conditions.
- **Rust resource shop:** a curated allowlist of raw resources (wood, stone, scrap), same shop rules and Admin Backend as prior phases.

**Done when:** you sell resources for coins in Minecraft or Stardew Valley, spend them on a self-hosted Rust server, and build/craft with what you bought there.

## Phase 4 — Fallout 4: heavier RPG stress test

- F4SE/Creation Kit adapter for Fallout 4, singleplayer save (no multiplayer needed — Fallout 4 Together remains too early for this).
- Deliberately the heaviest, deepest item/quest/faction system attempted so far. The goal of this phase is to find where the canonical schema breaks or needs extending, not just to add another game.
- Chosen over Fallout: New Vegas for this slot specifically (see [Games](Games)): more modern, actively maintained tooling (F4SE + Creation Kit + Papyrus, shared with Skyrim's large documentation base) and a meaningfully more stable base engine — New Vegas's older engine is well known for needing substantial stability patching before it's reliably moddable at all.
- **Fallout 4 resource shop and coins ↔ caps conversion:** a curated allowlist of ammo components/junk materials, plus the first real implementation of [Economy](Economy)'s ratio-conversion mechanic (vault coins ↔ Fallout caps at a set rate) — Fallout is the flagship example for this because caps are a meaningful native currency in a way Minecraft/Rust don't really have. Both the shop prices and the caps conversion rate are Admin Backend-configurable.

**Done when:** coins from ore sold in Minecraft buy materials or consumables in Fallout 4, with quest-locked or faction-specific items correctly excluded by the import rules, and coins can be converted to caps (and spent) in-game.

## Phase 5 — Hardening

Open-sourcing is no longer part of this phase: the repository has been public since 2026-12-28, with CONTRIBUTING.md and issue templates in place.

- Crash/abandon-session reconciliation (the `Locked` state from [Architecture](Architecture)) — hardened using real data from Phase 3's server-side testing, not just designed on paper.
- Self-hosting docs written for a stranger, not for you (assume zero context).
- Stand up the Discord server for community/communication once there's something worth discussing.

**Done when:** someone who isn't you can clone the repo, self-host an instance, and get at least one adapter running without asking you a question.

## Phase 5.5 — Distributed Community Hosting

Needs a real community to exist first, which is why this sits after Phase 5 rather than earlier. Goal: let the project run an official "cannon" server without the solo maintainer paying for or hosting all of it alone, by letting community members host pieces of the infrastructure. See [Architecture](Architecture) §5 for how this differs from — and doesn't reopen — the no-federation stance in [Decisions](Decisions) #3/#12.

- A preconfigured server binary/package/container (game server + required mods, pinned to the official MMO CPG configuration) that community members can run on their own hardware.
- A proxy layer so a community-hosted server's real IP isn't exposed to players — see [Decisions](Decisions) #G for the open technical question.
- Community standards for what's allowed to run as an "official" community server, plus a Discord-identity-based attribution model so a malicious or broken server is traceable to a person — see [Decisions](Decisions) #H.
- Stand up the actual official "cannon" server once the above exists. If anything is ever charged for, it is only access to the maintainer's own servers, to cover hosting ([Decisions](Decisions) #26).
- Self-hosting an entirely independent instance (per Decision #3, e.g. for a LAN party with friends) remains fully supported and unaffected by any of this — that path never talks to the official infrastructure at all.

**Done when:** a community member can run the official server package on their own machine, have it appear in the official server list attributed to their Discord identity, and players can connect to it without seeing the host's real IP.

## Phase 6 — Expansion

Long-term goal is as many games as reasonably possible. Everything in [Games](Games) not yet scheduled above is a candidate here, roughly grouped by why you'd reach for it next:

- **Similar-effort, more breadth:** Terraria, 7 Days to Die, Don't Starve Together, Valheim, Project Zomboid.
- **Deepest item systems / best schema fit:** Grim Dawn (ARPG loot — closest existing analog to the canonical schema), Baldur's Gate 3, Fallout: New Vegas, RimWorld.
- **Philosophically closest to Minecraft:** Vintage Story (manual C# mods, no Workshop at all).
- **Notable for being developer-sanctioned modding:** Cyberpunk 2077 (REDmod is CD Projekt Red's own official framework).
- **Now valid under the singleplayer-first model, previously excluded on multiplayer grounds:** Subnautica.
- **Direct reference for the [Economy](Economy) design:** Eco (Global Survival) — already simulates a working in-game economy.
- **Heavier lifts (bigger engines, less mature or more locked-in tooling):** Palworld, ARK: Survival Ascended, Conan Exiles.
- **Auction house** — player-driven marketplace for non-resource items (weapons, armor, tools), modeled on Hypixel Skyblock. Unscheduled: revisit once the resource shop pattern (Phases 1-4) is proven and a few games' worth of interesting non-resource items exist to make a market worth having. Full design in [Economy](Economy); open questions in [Decisions](Decisions) #F.
- **First-person hub/launcher game** — the long-term vision of a standalone client players launch that puts them inside the vault itself: a first-person lounge/lobby where you interact with your collection and walk through portals into connected game worlds, replacing the web dashboard as the "in-between" experience. Explicitly super-long-term; the web dashboard remains the deliberate stand-in indefinitely until there's real appetite to build a client.
- Avatar portability (Ready Player Me or VRM), if there's still appetite for it.
- Revisit cross-instance federation (Hypergrid-style) only if multiple self-hosted communities actually want to interoperate — distinct from Phase 5.5's community server hosting, see [Decisions](Decisions) #12.

## Explicit non-milestones

Not planned for any phase above unless a concrete need shows up: real-time (sub-heartbeat) sync, support for games with no legitimate standalone/self-hostable instance (see [Games](Games) — RuneScape, GTA V).

Ruled out: blockchain and NFTs. The vault database is the only record of ownership.
