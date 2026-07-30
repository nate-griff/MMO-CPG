# MMO CPG — Decisions Log

## Confirmed

| # | Decision | Choice | Rationale |
|---|---|---|---|
| 1 | Anchor game | Minecraft | Already owned/played; mature Fabric/Forge modding; trivial self-hosted dedicated servers |
| 2 | Checkout UX (MVP) | Web dashboard: pick destination game, see eligible/ineligible items with reasons, select what to bring | Simplest to build; no in-game networking beyond the adapter pulling a loadout. In-game/standalone "lobby" client explicitly deferred to Phase 6 |
| 3 | Vault hosting model | Self-hostable from day one, but single-instance only (no cross-instance federation) at MVP | Matches the "own our infrastructure" requirement without taking on Hypergrid-style cross-instance trust/provenance problems before the core translation layer is proven |
| 4 | Identity/auth | Discord OAuth | Community almost certainly already has Discord; also gives a natural community hub |
| 5 | Multiplayer requirement | **Not required.** A singleplayer world is a valid, isolated "island" for the vault — the adapter just needs to read/write that world's items and talk to the vault API. Multiplayer/dedicated-server support only matters later, for shared hangout spaces | Removes multiplayer maturity as a disqualifier for any game; widens the candidate pool considerably (see GAMES.md) |
| 6 | Game development sequencing | Minecraft (anchor) → **Stardew Valley** (Phase 2, client-embedded proof) → **Rust** (Phase 3, server-side proof) → **Fallout 4** (Phase 4, heavy-RPG stress test) | Sequenced by rising integration complexity: zero-hosting singleplayer first, then a self-hosted server adapter, then the deepest item/quest system attempted so far. Fallout 4 beats New Vegas for this slot on tooling maturity and engine stability (see GAMES.md) — New Vegas is still a strong Phase 6 addition |

## Open — needs a decision before/during Phase 1-2

| # | Question | Status | Leaning / options |
|---|---|---|---|
| B | Vault backend language/runtime | Not decided in this conversation | ARCHITECTURE.md's self-hosting requirements (single binary or one-file docker-compose, embedded SQLite default) point toward Go or Node/TypeScript; worth deciding once you're in Claude Code and can weigh your own familiarity/preference |
| C | Crash/abandoned-session reconciliation UX | Design sketched (`Locked` state, manual reconciliation) but not detailed | Needs a real design pass in Phase 5 — what does "manual reconciliation" actually look like for a solo operator? |
| D | Repo/community naming | "MMO CPG" is a working title only | Pick a real name before opening the repo publicly in Phase 5 |

## Non-decisions (deliberately deferred, not forgotten)

- Avatar portability approach (Ready Player Me vs. VRM) — Phase 6, not required.
- Currency exchange-rate design (1 diamond = X coins, etc.) — needs real category/tier data from Phase 1-2 before it can be designed sensibly.
- Cross-instance federation model — revisit only if multiple self-hosted communities actually want it.
- Blockchain/NFT custody backend — explicitly not planned; would need a concrete forcing reason to reconsider.
