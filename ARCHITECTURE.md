# MMO CPG — Architecture

## 1. Requirements

**Functional**
- A player can own items that exist independently of any single game.
- A player can check out a subset of their items before launching a specific game; only checked-out items are usable in that session.
- A destination game only accepts items its adapter has explicitly allowed (by category/subcategory/tier), not arbitrary items.
- Item state changes during a session (durability, consumption, quantity) reconcile back to the vault.
- An item can never be simultaneously live/usable in two places.
- A player logs in once (Discord OAuth) and that identity is shared across the web dashboard and every game adapter.
- **A game does not need multiplayer/dedicated-server support to be a valid adapter target.** A player's singleplayer world is a valid, isolated "island" — the adapter just needs to read/write items from wherever the game's save data lives (a local client process or a server process) and talk to the vault API. Multiplayer/dedicated-server support only matters for the later shared-hangout-space use case (see VISION.md); it is not required for the core item-portability loop. This meaningfully widens the candidate list — see GAMES.md.

**Non-functional**
- Self-hostable from day one: any community should be able to stand up their own vault instance without needing infrastructure expertise. Setup should be closer to "run one command" than "a weekend project" (this is an explicit product requirement, not just a nice-to-have).
- Small scale for MVP: single instance, single community, low request volume. Do not design for planet-scale; design for "doesn't fall over with 50 concurrent players."
- Anti-duplication matters more than throughput or latency. A slow, safe checkout beats a fast, exploitable one.
- Solo-developer-friendly at MVP stage: prefer fewer moving parts over theoretically-more-correct distributed-systems patterns.

**Constraints**
- Solo dev initially, private repo, no community contributions yet (see DECISIONS.md / ROADMAP.md for the open-sourcing trigger).
- No cooperation from original game studios — everything must work as a mod/adapter against a self-hosted dedicated server.
- No blockchain/NFT dependency for MVP (see VISION.md non-goals).

## 2. High-level design

```
                    ┌─────────────────────────┐
                    │      Web Dashboard       │   Discord OAuth login
                    │  (view vault, checkout)  │
                    └────────────┬─────────────┘
                                 │ HTTPS/REST
                                 ▼
                    ┌─────────────────────────┐
                    │       Vault Service       │
                    │ (owns canonical items,    │
                    │  import rules, sessions,  │
                    │  identity)                │
                    └──┬──────────────────┬─────┘
                       │                  │
              adapter API           adapter API
                       │                  │
        ┌──────────────▼───┐      ┌───────▼───────────┐
        │ Minecraft Adapter │      │  Game B Adapter    │
        │ (Fabric mod)      │      │  (TBD engine)       │
        └──────────────┬────┘      └───────┬────────────┘
                       │                    │
              Minecraft dedicated    Game B dedicated
              server (self-hosted)   server (self-hosted)
```

The vault service is the single source of truth. Adapters are dumb by design: they ask "what am I allowed to give this player right now," render that into native items, and later report back what changed. All translation-rule and eligibility logic lives centrally in the vault, not duplicated per adapter, so adding a game means writing a thin adapter, not re-implementing governance.

**Two adapter deployment modes, both first-class:**
- **Server-side adapter** — runs as a plugin/mod on a dedicated server process (e.g. a Rust Oxide plugin, a Fabric server mod). Talks to the vault over the network from the server.
- **Client-embedded adapter** — runs inside the player's own singleplayer game client (e.g. a SMAPI mod in a Stardew Valley save, a Creation Kit/F4SE mod in a Fallout 4 save). Talks to the vault directly from the player's machine. No hosting required at all for this mode — this is the simpler of the two, and it's enough to prove the whole vault/translation loop end-to-end without standing up any server infrastructure.

The diagram above shows the server-side case; a client-embedded adapter is the same box, just running on the player's machine instead of a hosted process.

## 3. Data model

### CanonicalItem

The normalized form every item is stored as, independent of origin game.

```
CanonicalItem {
  id: uuid
  ownerId: uuid                  // player
  category: enum                 // Weapon, Armor, Tool, Material, Consumable,
                                  // BuildingBlock, Currency, Cosmetic, Special
  subcategory: string             // "Sword", "Bow", "Pickaxe", "Potion", ...
  tier: int (1-10)                 // coarse power/rarity band
  material: string (optional)     // "Wood", "Iron", "Diamond", "Steel", ...
  element: string (optional)      // "Fire", "Ice", "Physical", ...
  stats: {                         // normalized 0.0-1.0; each adapter rescales
    power: float (optional)        // to its own native ranges
    durability: float (optional)
    defense: float (optional)
  }
  quantity: int                   // for stackables
  originGame: string               // where it was first minted, for provenance
  originItemId: string             // native id in the origin game, for debugging
  tags: string[]                   // free-form escape hatch for edge cases
  vaultState: enum                 // Stored, CheckedOut, Consumed, Locked
  checkedOutTo: { gameId, sessionId } (optional)
}
```

`tags` is deliberately loose. The category/subcategory/tier/material/element fields cover the 90% case a rules engine can reason about; `tags` covers the long tail without forcing a schema migration every time a weird item shows up.

### ImportRule

Per game adapter, per category — this is what makes item flow "governed" rather than "anything goes."

```
ImportRule {
  gameId: string
  category: enum
  allowed: bool
  subcategoryAllowlist: string[] (optional)   // if set, only these subcategories pass
  subcategoryDenylist: string[] (optional)    // if set, these are blocked even if category allowed
  maxTier: int (optional)                     // cap on power level accepted
  translation: {
    // maps canonical (category, subcategory, material, tier) -> native item id
    // + a stat-rescale function (canonical 0-1 -> this game's native stat range)
  }
}
```

Example: Minecraft's ruleset allows `Weapon > Sword/Axe/Bow`, denies `Weapon > Rifle/Pistol` outright (no native equivalent, and it's the platform's explicit design intent — see VISION.md), allows `BuildingBlock > *`, and caps `Weapon` tier at 7 (no importing a tier-10 endgame legendary as a day-one item).

### Session / Checkout

```
CheckoutSession {
  id: uuid
  playerId: uuid
  gameId: string
  itemIds: uuid[]           // canonical items included in this session
  startedAt, lastHeartbeatAt, endedAt
  status: enum              // Active, Reconciled, Abandoned
}
```

## 4. Checkout flow (the core loop)

1. Player logs into the web dashboard via Discord OAuth.
2. Player picks a destination game. Dashboard calls the vault for that game's `ImportRule` set and evaluates every `Stored` item the player owns, marking each eligible/ineligible with a human-readable reason ("tier too high," "category not accepted," etc.) — this satisfies the "show me what could work before I commit" UX from the interview.
3. Player selects which eligible items to bring. Vault creates a `CheckoutSession`, flips those items to `CheckedOut`, and issues a session token.
4. Player launches the game. The adapter mod authenticates the player (Discord-linked account) against the vault API, pulls the active session's item list, runs each through the game's translation rules, and spawns native items in-game (e.g., a supply crate on first join, or a `/vault claim` command).
5. While the session is active, the adapter periodically (e.g., every 60s) reports a heartbeat + current item state (durability, consumed, quantity changes) back to the vault. This is the anti-dupe backbone: the vault always knows which items are "hot" and where.
6. On logout, the adapter sends a final reconciliation: what's left, in what state. Vault updates the canonical records and flips them back to `Stored` (or `Consumed`/`Locked` as appropriate).
7. **Crash/abandon case:** if heartbeats stop without a clean reconciliation, the vault does **not** guess. It flips those items to `Locked` after a timeout, not back to `Stored` and not left `CheckedOut` — locked items are excluded from any new checkout until a manual reconciliation step runs. Losing convenience temporarily is an acceptable trade for never risking a dupe. This reconciliation UX is an open design item — flagged in DECISIONS.md.

## 5. Hosting / self-hosting model

Confirmed decision: **self-hostable from day one**, but scoped narrowly for MVP — each community runs one independent vault instance; there is **no cross-instance federation** (no item transfer between two different communities' vaults) at MVP. That's a meaningfully different, much harder problem — it requires signed item provenance and trust between operators, similar to what OpenSimulator's Hypergrid does for avatar/inventory travel between independently-run servers. Hypergrid is the right long-term reference to study, but building single-instance self-hosting first and deferring federation avoids taking on that trust/provenance problem before the core translation layer even works.

Practical implications for "not a weekend project to set up":
- Vault service ships as a single self-contained binary or a one-file `docker-compose.yml`.
- Default storage is embedded (SQLite) with an optional swap to Postgres for anyone who wants it — no separate database server required to get started.
- One `.env` (Discord OAuth client id/secret, a base URL) is the only required configuration.
- Adapter mods are distributed normally through existing mod platforms (e.g., Modrinth/CurseForge for the Minecraft adapter) and just need the vault instance's URL configured.

## 6. API sketch (vault service, REST)

```
POST   /auth/discord/callback         # OAuth login
GET    /players/me                    # current player profile
GET    /players/me/items              # list owned CanonicalItems
GET    /games/:gameId/import-rules    # ruleset for a destination game
POST   /games/:gameId/eligibility     # evaluate a set of items against that game's rules
POST   /sessions                      # create CheckoutSession (checkout)
GET    /sessions/:id                  # adapter fetches active session + items
POST   /sessions/:id/heartbeat        # adapter reports item state mid-session
POST   /sessions/:id/reconcile        # adapter reports final state, closes session
```

Adapters only ever talk to `/sessions/*` and `/games/:gameId/import-rules`. The dashboard uses the rest. Keeping that boundary narrow means a new adapter is a small, well-defined integration surface.

## 7. Trade-offs made explicit

| Decision | Chosen | Alternative | Why |
|---|---|---|---|
| Sync frequency | Periodic heartbeat (~60s) + explicit reconcile | True real-time sync | Real-time is safer but far more engineering for MVP; heartbeat is a reasonable middle ground against crash-duping |
| Category rules vs. per-item translation table | Category-based | Hand-authored 1:1 table per item pair | Category rules scale O(1) per new game; a translation table scales O(n²) across all game pairs |
| Storage | SQLite by default, Postgres optional | Postgres-only | Zero-dependency self-hosting beats marginal scale headroom nobody needs yet |
| Federation | Single-instance only for MVP | Cross-instance (Hypergrid-style) federation | Federation adds a trust/provenance problem on top of an already-hard anti-dupe problem; sequence them |
| Custody backend | Plain relational DB | Blockchain/NFT (e.g. ERC-6551) | A DB gives the same practical custody guarantee at MVP scale with far less complexity; revisit only if there's a concrete reason (real cross-instance/decentralized trust need) |

## 8. What to revisit as this grows

- Federation across independently-run vault instances (Hypergrid-style), once single-instance self-hosting and the translation layer are proven.
- Real-time (rather than heartbeat) sync, if crash/dupe incidents in practice show heartbeat isn't tight enough.
- Avatar portability (Ready Player Me or VRM/glTF) — deliberately out of scope until item interop actually works end-to-end.
- Shared currency/exchange rates between games — needs the category/tier system to be stable first, since exchange rates will likely key off tier.
- Moving off SQLite to Postgres-by-default if a self-hosted instance's community grows past what SQLite comfortably handles.
