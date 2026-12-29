# MMO CPG — Candidate Games

Every game evaluated against the same criteria: **mod/server control model** (do you own the files, or are you dependent on a platform?), **session model** (singleplayer world, multiplayer dedicated server, or both), **item/inventory depth**, **price**, and **legal risk**. Prices as of July 2026; all of them fluctuate with sales.

**Important framing correction:** multiplayer/dedicated-server support is *not* a requirement for a game to be a valid adapter target (see [Decisions](Decisions) #5). A singleplayer world is a valid, isolated "island" — the adapter just needs to read/write that world's items and talk to the vault API from wherever the game runs (a local client or a hosted server). Dedicated-server support only matters later, for the shared-hangout-space feature. So almost nothing below is a hard "no" — the only real exclusions are the two games with genuine legal/technical blockers (RuneScape, GTA V), explained in their own section. Everything else is a "when," not an "if." The long-term goal is as many games as reasonably possible.

This page is organized by where a game actually stands, not just by comparison data: [Implemented](#implemented-games), [In Development](#games-in-development), [Planned](#planned-games) (locked roadmap slots), [TBD](#tbd-games) (candidates, unscheduled), and [Not Implementing](#not-implementing).

## Background

### Control model, explained

This is still the deciding axis for which game to build *first*, even though nothing is excluded long-term:

- **Full control** — mods are files you download and place yourself (a `mods`/`plugins` folder you own), on a client or server binary you run. This is the Minecraft model. CurseForge/Nexus are just download sources in this model, not a dependency the game requires at runtime.
- **CurseForge-based** — the game's own mod system is built around CurseForge as the distribution/runtime mechanism. Less "yours" than full manual control, but not tied to Steam, which is the preference you flagged.
- **Steam Workshop-dependent** — mods are distributed and, in some cases, version-enforced through Steam Workshop. Works fine, but ties the project to Steam's ecosystem and subscription model rather than files you control.
- **Platform-locked / walled garden** — the publisher controls which mod platforms are even allowed to exist. This is the one thing worth actually avoiding, regardless of technical merits.

### Citizenship tiers

Every game adapter is eventually classified into one of three tiers, describing how deeply it's integrated into the platform's economic model (see [Economy](Economy)) rather than just whether an adapter technically exists. Control model (above) is a strong predictor of which tiers are realistically reachable — a full-control, deeply-moddable game can build a genuine in-game vault UI; a Workshop-locked or platform-restricted one may struggle to reach First Class no matter the effort put in.

**First-class citizenship**
- Full categorization (category/subcategory/tier/damage/value) for the game's common items — not just enough to pass a demo, an actually-maintained item mapping.
- A balanced resource-shop presence: only a curated, deliberately chosen set of items can be sold for vault currency, at values balanced against the rest of the platform's economy (see [Economy](Economy)).
- Stable vault interaction, preferably **in-game** (a mod-driven UI/command set), not just a web-dashboard round trip.

**Second-class citizenship**
- In-game vault system interaction exists (even if less polished than first-class).
- Some of the game's most common items are indexed into the vault system and are cross-platform (item transfer works for at least the common cases, not necessarily the whole item pool).
- A decent selling ecosystem / value-transfer system exists, even if not as tightly balanced as first-class requires.

**Third-class citizenship**
- No requirement for in-game vault UI — interaction can happen entirely at game entry/exit (e.g. a web dashboard checkout before launching, a reconcile step on quit) rather than through an in-game mod interface.
- No requirement for item transferability at all.
- Still requires **some** value-transfer system — at minimum, a currency conversion (e.g. Fallout caps ↔ vault coins at a set ratio). A game with literally no economic connection to the vault isn't a third-class citizen, it's just not integrated yet.

Citizenship class is aspirational until an adapter is actually built and evaluated against these criteria — it isn't assigned to a game just because it's on this page. See each game's entry below for its current status.

What each tier requires technically is in the [adapter requirements](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-adapter-requirements-design.md): third class meets the rules marked for all tiers, second and first class also meet those marked 2+, and a tier is earned by passing the checks. Third class can't be earned until the vault has currency conversion.

## Implemented Games

None yet. The first entries land once a Phase 1+ adapter actually ships against these criteria — see [Roadmap](Roadmap).

## Games in Development

**Minecraft** — Phase 1's client mod round-trip (link → import → checkout → claim, plus a resource shop) is implemented and released, most recently as [v0.3.0](https://github.com/nate-griff/MMO-CPG/releases/tag/v0.3.0); see the [Minecraft Adapter](Minecraft-Adapter) page for install/usage instructions, and [Roadmap](Roadmap)'s Phase 1 entry for exactly what's in and out of scope at this stage. Phase 1.5 (a server-side deployment, so that players on a server need no `op` and the server, not each player's game, moves their items) is released in `v0.2.0`.

**Stardew Valley** — an early test build of a SMAPI mod that sells crops and buys them back is released in [v0.3.0](https://github.com/nate-griff/MMO-CPG/releases/tag/v0.3.0); see the [Stardew Adapter](Stardew-Adapter) page and [Roadmap](Roadmap) Phase 2. Much of it has not been tried in the game, and nobody has yet spent coins across the two games.

| Game | Roadmap phase | Control model | Session model | Item/inventory depth | Target citizenship |
|---|---|---|---|---|---|
| **[Minecraft](Minecraft-Adapter)** | Phase 1 → 1.5 (anchor game) | Full control (Forge/Fabric) | Singleplayer or dedicated server, both native | Deep, block+item based | First-class |
| **[Stardew Valley](Stardew-Adapter)** | Phase 2 | Full control (SMAPI) | Singleplayer only so far | Moderate (seven crops so far) | First-class |

## Planned Games

Locked development sequencing — see [Decisions](Decisions) #6 and [Roadmap](Roadmap) for full phase detail. Each targets **First-class citizenship** eventually (all four are full-control modding ecosystems, which makes an in-game vault UI realistic); the phase that lands each game is scoped to prove the interop/schema risk for that slot first; the shop and full balancing work that completes first-class citizenship follows in the same phase or shortly after (see [Roadmap](Roadmap) for exactly what ships when).

| Game | Roadmap phase | Control model | Session model | Item/inventory depth | Target citizenship |
|---|---|---|---|---|---|
| Stardew Valley | Phase 2 | Full control (SMAPI, Nexus-style Mods folder) | Singleplayer native; multiplayer via community headless solutions | Moderate (crops, forage, crafted goods) | First-class |
| Rust | Phase 3 | Full control (Oxide/uMod or Carbon — plugin folder, not Workshop) | Server-only (no offline singleplayer mode) | Deep (weapons, tools, resources, building) | First-class |
| Fallout 4 | Phase 4 | Full control (Nexus Mods + F4SE/Creation Kit) | Singleplayer native and fully sufficient | Very deep | First-class |

1. **Minecraft** (see [Games in Development](#games-in-development) above, and the [Minecraft Adapter](Minecraft-Adapter) page — kept here too since the rest of this list's sequencing rationale refers back to it) — anchor game. Singleplayer round-trip proves the core canonical-item schema (Phase 1); its resource shop lands in the same phase, giving it the earliest realistic shot at first-class citizenship. Phase 1.5 follows with a server-side deployment hardening the existing modded client — a singleplayer client-embedded mode can't stop a player from self-granting items in creative mode, a live server can. Phase 1.6 then extends that server to vanilla (unmodded) clients via a chest/chat UI. Phase 1.5 is likely the canonical production deployment once it exists. See [Decisions](Decisions) #17.
2. **Stardew Valley** — first real second-game interop demo. Client-embedded adapter (SMAPI), zero hosting required — the lowest-friction way to prove the vault + translation loop end-to-end. Gets its own resource shop in Phase 2. The [first version](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-stardew-adapter-design.md) only sells crops and buys goods, storing no items, so it may not yet count as second class. Note: still client-embedded-only with no server-authoritative hardening planned, so its vault has to take what it reports: give accounts only to people you would trust with that ([Decisions](Decisions) #24).
3. **Rust** — first adapter for a game with no singleplayer option at all (Oxide/Carbon plugin on a self-hosted dedicated server). Minecraft's Phase 1.5 already proves the server-side deployment mode itself, so Rust's distinguishing test is a genuinely different, PvP/combat-flavored persistent multiplayer environment rather than being first to try server deployment. Resource shop in Phase 3.
4. **Fallout 4** — heavier RPG-depth stress test against a much richer item/quest/faction system than the first three games. Chosen over Fallout: New Vegas for this specific slot: F4SE + Creation Kit + Papyrus is the more modern, actively maintained tooling stack (and shares Papyrus with Skyrim's much larger documentation base), and Fallout 4's engine is meaningfully more stable out of the box — New Vegas's older engine is well known in the community for needing substantial third-party stability patching before it's reliably moddable at all. New Vegas remains a strong later addition (cheaper, arguably the best-written entry in the franchise), just not the lower-friction pick for this slot. Fallout 4's Phase 4 resource shop is also where the coins ↔ caps ratio-conversion mechanic from [Economy](Economy) gets its first real implementation. Like Stardew, it's client-embedded-only with no server-authoritative hardening planned (no viable multiplayer path exists at all here), so its vault has to take what it reports: give accounts only to people you would trust with that ([Decisions](Decisions) #24).

## TBD Games

Candidates, not yet scheduled on any Roadmap phase — everything here is a "when," not an "if" (see [Roadmap](Roadmap) Phase 6). Roughly grouped by why you'd reach for it next; no citizenship targets assigned yet since none of these has real design work behind it.

| Game | Control model | Session model | Item/inventory depth | Price (Jul 2026) | Notes |
|---|---|---|---|---|---|
| Terraria | Full control (tModLoader) | Singleplayer or dedicated server, both native | Deep | Likely owned/cheap | Good full-control fit — deprioritized only because it's thematically close to Minecraft; strong pick as game #3-ish once the core loop is proven |
| 7 Days to Die | Full control — deliberately has no Steam Workshop integration at all | Singleplayer or dedicated server, both native | Deep (survival/building/crafting) | ~$45 (watch for sales) | Good fit, least distinctive flavor vs. Rust/Conan |
| Don't Starve Together | Full control (folder-based mods; Steam Workshop is an optional convenience layer, not required) | Solo-hosted "server of one" is possible, but the game is built multiplayer-first | Moderate (survival/crafting items) | ~$15 | Strong candidate |
| Valheim | Full control (BepInEx — plugins folder, not Workshop) | Singleplayer or dedicated server, both native | Deep (survival/building items) | ~$10-20 now; price rising in September per recent reporting | Good fit, not owned |
| Skyrim (Special Edition) | Full control (Nexus Mods + SKSE + mod managers — the deepest manual-control ecosystem evaluated, deeper than Minecraft's by mod count) | Singleplayer native and fully sufficient; multiplayer only via unofficial third-party projects | Very deep | $39.99 | Only gated by cost/interest, which you already flagged |
| Grim Dawn | Full control (official Asset Manager/Database/Quest/Conversation editors — the same tools the devs use, free to all owners) | Singleplayer or LAN | Very deep — ARPG loot systems are already category+tier+rarity+stats, essentially the canonical schema already implemented | ~$10-20, frequently much cheaper on sale | Arguably the closest existing analog to the `CanonicalItem` model of anything evaluated |
| Baldur's Gate 3 | Full control (Larian's own official in-game Toolkit, free, actively being expanded through 2026) | Singleplayer or co-op, both native | Very deep — built-in rarity/tier system maps almost directly onto the canonical item schema | ~$45-60 | Great long-term fit; deprioritized for now purely because the toolkit/engine (100GB) is a much bigger lift than earlier picks |
| Fallout: New Vegas | Full control (GECK/NVSE + Nexus Mods, 41,000+ mods) | Singleplayer native | Very deep (weapons, factions, reputation) | $9.99 (was $0.99 on a recent sale) | Older, crashier base engine than Fallout 4, well known for needing stability patching; Fallout 4 chosen instead for the Planned-games heavy-RPG slot |
| RimWorld | Full control — genuinely dual-mode: Steam Workshop **or** a fully separate manual `Mods` folder, your choice | Singleplayer (no native multiplayer) | Deep (crafting, resources, apparel, colony economy) | ~$35 | Strong thematic breadth (colony sim vs. action/RPG) |
| Vintage Story | Full control (C# mod API, zero Steam Workshop involvement; server auto-delivers its mod list to clients on connect) | Singleplayer or dedicated server, both native | Deep (crafting, geology, building) | ~$20 (partly sold outside Steam too) | Closest in philosophy to Minecraft of anything on this list |
| Subnautica | Full control (BepInEx is now the standard; QModManager was deprecated with the 2.0 "Living Large" update) | **Singleplayer only, officially — no multiplayer exists at all** | Deep (crafting, base-building, resource gathering) | Often very cheap on sale | Fully valid under the singleplayer-first model |
| Cyberpunk 2077 | Full control via **REDmod**, CD Projekt Red's own official mod framework (free DLC since patch 1.6) | Singleplayer only | Deep (weapons, cyberware, clothing) | Varies, frequently discounted | Notable for being developer-sanctioned modding, similar spirit to Mojang/Fabric |
| Project Zomboid | Full control (Steam Workshop and manual Lua mod folders both supported) | Singleplayer or self-hosted dedicated server | Very deep, one of the most granular inventory systems evaluated | ~$15 | Less thematic overlap with the Planned-games lineup |
| Palworld | Full control for PAK/PalSchema mods; UE4SS/Lua mods also file-based (not Workshop). Distributed via both Nexus and CurseForge | Singleplayer native; full gameplay-affecting mods on a *dedicated server* currently need Windows hosting | Deep (base-building, crafting, creatures) | $29.99 (25-30% off now) | Promising; the Windows-hosting caveat only matters once you want multiplayer |
| ARK: Survival Ascended | **CurseForge-based** (moved off Steam Workshop entirely; cross-platform mod system) | Singleplayer or dedicated server, both native | Very deep (items + creature taming) | ~$45 | Matches the CurseForge preference directly; young/still-settling platform, keep mod count low |
| Conan Exiles | **Steam Workshop-dependent** (hard version-matching enforced between server and clients) | Singleplayer or dedicated server, both native | Deep (survival/building/crafting) | $11.99 at -70% right now | The most Workshop-locked-in option that isn't excluded outright |
| Eco (Global Survival) | Full control (C#/Unity ModKit) | Dedicated-server-first design, but has a sandbox/singleplayer mode too | Deep, and uniquely: **already simulates a working in-game economy/currency system** | ~$20-30 | The closest existing reference for [Economy](Economy)'s design — worth revisiting once the shop/currency system is live and needs a sanity check against a game that already models this |

## Not Implementing

| Game | Why excluded |
|---|---|
| RuneScape | No offline/singleplayer client exists at all — every session requires Jagex's live servers, so there's no such thing as a standalone instance to point an adapter at. Not self-hostable in any sanctioned way. Jagex also actively pursues legal action (domain takedowns, UDRP complaints) against private servers, ongoing into 2025-2026 — high legal risk on top of the technical blocker. |
| GTA V | **Platform-locked** — Rockstar/Take-Two own FiveM, the only authorized multiplayer platform, and a Jan 2026 license explicitly bans non-GTA IP content; singleplayer save-modifying tools have also drawn account bans historically due to shared save/anti-tamper systems. Modding it to pull in foreign-game items risks the same IP/ToS enforcement Take-Two applies everywhere else in their ecosystem, regardless of singleplayer vs. multiplayer. |
