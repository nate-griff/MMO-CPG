# MMO CPG — Roadmap

Phased, not dated — this is a solo/hobby project at MVP stage, so sequence matters more than deadlines. Each phase should produce something concretely demonstrable before moving on. Game sequencing is locked (see DECISIONS.md #6 and GAMES.md); everything not yet scheduled is a "when," not an "if."

## Phase 0 — Foundation

- Private GitHub repo (solo dev, no external contributors yet).
- Vault service skeleton: Discord OAuth login, empty player/item tables, SQLite storage, `docker-compose.yml`.
- `CanonicalItem` and `ImportRule` schemas implemented (see ARCHITECTURE.md), even with no adapters using them yet.
- Minimal web dashboard: login, empty "your items" view.

**Done when:** you can log in with Discord and see an empty vault, self-hosted from a fresh clone with no manual steps beyond filling in one `.env`.

## Phase 1 — Minecraft: vault round-trip (anchor game)

- Fabric mod for Minecraft that can push a player's in-game inventory into canonical form and pull it back out. **Singleplayer is sufficient** — no dedicated server needed yet; the mod talks to the vault directly from your own world.
- Prove the category/tier/material schema actually holds up against real Minecraft items before a second game is involved — this is the highest-risk assumption in the whole design, so validate it against one game first.
- Web dashboard shows real items with real categories.

**Done when:** you can hold a diamond sword in Minecraft, have it appear correctly categorized in the web dashboard, and pull it back into a fresh Minecraft world.

## Phase 2 — Stardew Valley: first real interop demo

- SMAPI mod for Stardew Valley. Client-embedded adapter, singleplayer save, zero hosting required — this is deliberately the lowest-friction second integration, to prove the vault + translation loop end-to-end before adding any server-side complexity.
- Write `ImportRule` sets for both Minecraft and Stardew Valley (what crosses, what's blocked, tier caps).
- Full checkout flow end-to-end: web dashboard eligibility check → checkout → claim in-game → heartbeat → reconcile.

**Done when:** you mine materials in Minecraft, check them into Stardew Valley, and plant/craft/use them there. This is the "it actually works" milestone — the demo you'd show someone to explain the whole idea in 30 seconds.

## Phase 3 — Rust: first server-side adapter

- Oxide or Carbon plugin for Rust, running on a self-hosted dedicated server — the first adapter that isn't client-embedded. This exercises the other deployment mode from ARCHITECTURE.md (server-side adapter talking to the vault over the network) and is a genuinely different technical proof than Stardew's singleplayer-save model.
- Extend `ImportRule` sets to a third, much more combat/PvP-flavored item pool (weapons and explosives get blocked at the fantasy/farm-game border — a real test of the category rules doing their job, not a degenerate case where everything passes).
- Validate the heartbeat/reconcile flow against a live, persistent server process instead of a save file — this is where crash/abandon-session handling (the `Locked` state in ARCHITECTURE.md) first actually matters and should get real testing.

**Done when:** you gather resources in Minecraft or Stardew Valley, check them into a self-hosted Rust server, and build/craft with them there.

## Phase 4 — Fallout 4: heavier RPG stress test

- F4SE/Creation Kit adapter for Fallout 4, singleplayer save (no multiplayer needed — Fallout 4 Together remains too early for this).
- Deliberately the heaviest, deepest item/quest/faction system attempted so far. The goal of this phase is to find where the canonical schema breaks or needs extending, not just to add another game.
- Chosen over Fallout: New Vegas for this slot specifically (see GAMES.md): more modern, actively maintained tooling (F4SE + Creation Kit + Papyrus, shared with Skyrim's large documentation base) and a meaningfully more stable base engine — New Vegas's older engine is well known for needing substantial stability patching before it's reliably moddable at all.

**Done when:** an item that started as raw ore in Minecraft ends up as a crafted item or consumable in Fallout 4, with quest-locked or faction-specific items correctly excluded by the import rules.

## Phase 5 — Hardening + open-sourcing

- Crash/abandon-session reconciliation (the `Locked` state from ARCHITECTURE.md) — hardened using real data from Phase 3's server-side testing, not just designed on paper.
- Self-hosting docs written for a stranger, not for you (assume zero context).
- Open the private repo publicly; add CONTRIBUTING.md, issue templates.
- Stand up the Discord server for community/communication once there's something worth discussing.

**Done when:** someone who isn't you can clone the repo, self-host an instance, and get at least one adapter running without asking you a question.

## Phase 6 — Expansion

Long-term goal is as many games as reasonably possible. Everything in GAMES.md not yet scheduled above is a candidate here, roughly grouped by why you'd reach for it next:

- **Similar-effort, more breadth:** Terraria, 7 Days to Die, Don't Starve Together, Valheim, Project Zomboid.
- **Deepest item systems / best schema fit:** Grim Dawn (ARPG loot — closest existing analog to the canonical schema), Baldur's Gate 3, Fallout: New Vegas, RimWorld.
- **Philosophically closest to Minecraft:** Vintage Story (manual C# mods, no Workshop at all).
- **Notable for being developer-sanctioned modding:** Cyberpunk 2077 (REDmod is CD Projekt Red's own official framework).
- **Now valid under the singleplayer-first model, previously excluded on multiplayer grounds:** Subnautica.
- **Direct reference for the eventual shared-currency layer:** Eco (Global Survival) — already simulates a working in-game economy.
- **Heavier lifts (bigger engines, less mature or more locked-in tooling):** Palworld, ARK: Survival Ascended, Conan Exiles.
- Standalone in-game "lobby" client: the middle-layer experience between worlds that the web dashboard currently stands in for.
- Avatar portability (Ready Player Me or VRM), if there's still appetite for it.
- Shared currency/exchange-rate layer between games' native currencies, once category/tier data from real usage exists to base exchange rates on (Eco is worth revisiting as a design reference at this point).
- Revisit cross-instance federation (Hypergrid-style) only if multiple self-hosted communities actually want to interoperate.

## Explicit non-milestones

Not planned for any phase above unless a concrete need shows up: blockchain/NFT backend, real-time (sub-heartbeat) sync, support for games with no legitimate standalone/self-hostable instance (see GAMES.md — RuneScape, GTA V).
