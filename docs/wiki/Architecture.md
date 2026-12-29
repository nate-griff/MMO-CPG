# MMO CPG — Architecture

## 1. Requirements

**Functional**
- A player can own items that exist independently of any single game.
- A player can check out a subset of their items before launching a specific game; only checked-out items are usable in that session.
- A destination game only accepts items its adapter has explicitly allowed (by category/subcategory/tier), not arbitrary items.
- Item state changes during a session (durability, consumption, quantity) reconcile back to the vault.
- An item can never be simultaneously live/usable in two places. The full rules, and where the code doesn't meet them yet, are in the [item custody rules](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-item-custody-rules-design.md).
- A player logs in once (Discord OAuth) and that identity is shared across the web dashboard and every game adapter.
- **A game does not need multiplayer/dedicated-server support to be a valid adapter target.** A player's singleplayer world is a valid, isolated "island" — the adapter just needs to read/write items from wherever the game's save data lives (a local client process or a server process) and talk to the vault API. Multiplayer/dedicated-server support only matters for the later shared-hangout-space use case (see [Vision](Vision)); it is not required for the core item-portability loop. This meaningfully widens the candidate list — see [Games](Games).

**Non-functional**
- Self-hostable from day one: any community should be able to stand up their own vault instance without needing infrastructure expertise. Setup should be closer to "run one command" than "a weekend project" (this is an explicit product requirement, not just a nice-to-have).
- Small scale for MVP: single instance, single community, low request volume. Do not design for planet-scale; design for "doesn't fall over with 50 concurrent players."
- Anti-duplication matters more than throughput or latency. A slow, safe checkout beats a fast, exploitable one.
- Solo-developer-friendly at MVP stage: prefer fewer moving parts over theoretically-more-correct distributed-systems patterns.
- Admin/economy-configuration surface is kept separate from the player-facing surface and not exposed the same way — see the Admin Backend section below.

**Constraints**
- Solo dev initially, no community contributions yet. The repository has been public since 2026-12-28.
- No cooperation from original game studios — everything must work as a mod/adapter, in a singleplayer save or on a self-hosted server.
- No blockchain and no NFTs: the vault database is the only record of ownership (see [Vision](Vision) non-goals).

## 2. High-level design

```
                    ┌──────────────────────────┐
                    │      Web Dashboard       │   Discord OAuth login
                    │  (view vault, checkout)  │
                    └────────────┬─────────────┘
                                 │ HTTPS/REST
                                 ▼
                    ┌───────────────────────────┐
                    │       Vault Service       │
                    │ (owns canonical items,    │
                    │  import rules, sessions,  │
                    │  identity)                │
                    └──┬──────────────────┬─────┘
                       │                  │
              adapter API           adapter API
                       │                  │
        ┌──────────────▼────┐      ┌──────▼─────────────┐
        │ Minecraft Adapter │      │  Stardew Adapter   │
        │ (Fabric mod)      │      │  (SMAPI, early)    │
        └──────────────┬────┘      └───────┬────────────┘
                       │                   │
              Minecraft world or     The player's own
              self-hosted server     Stardew save
```

The vault service is the single source of truth. Adapters are dumb by design: they ask "what am I allowed to give this player right now," render that into native items, and later report back what changed. All translation-rule and eligibility logic lives centrally in the vault, not duplicated per adapter, so adding a game means writing a thin adapter, not re-implementing governance.

**Two adapter deployment modes, both first-class:**
- **Server-side adapter** — runs as a plugin/mod on a dedicated server process (e.g. a Rust Oxide plugin, a Fabric server mod). Talks to the vault over the network from the server.
- **Client-embedded adapter** — runs inside the player's own singleplayer game client (e.g. a SMAPI mod in a Stardew Valley save, a Creation Kit/F4SE mod in a Fallout 4 save). Talks to the vault directly from the player's machine. No hosting required at all for this mode — this is the simpler of the two, and it's enough to prove the whole vault/translation loop end-to-end without standing up any server infrastructure.

The diagram above shows the server-side case; a client-embedded adapter is the same box, just running on the player's machine instead of a hosted process.

Minecraft is the first (and so far only planned) game to use **both** modes across its own lifecycle rather than picking one: client-embedded for the singleplayer schema-proving round-trip ([Roadmap](Roadmap) Phase 1), then server-side for the trust-hardened, canonical production deployment ([Roadmap](Roadmap) Phase 1.5) — see [Decisions](Decisions) #17 for why. Every other planned game commits to a single mode for its whole roadmap slot.

### Admin Backend

A separate HTTP surface from the player-facing vault API — its own listener (`ADMIN_PORT`) **and its own origin** (a separate hostname, `ADMIN_BASE_URL`), not just a different route prefix or port — so it can be kept off the public-facing surface entirely without affecting player-facing availability. An operator who never points DNS or a reverse proxy at it has an admin surface that's unreachable from anywhere but the host itself (the shipped `docker-compose.yml` publishes it on loopback only). This is where an instance operator manages the economy and the catalog: the vault slot pricing curve (see [Economy](Economy)), each game's item catalog (`GameItemMapping` below — which native items the vault accepts, and how they're categorized and tiered), and each game's resource-shop listings (allowlist plus buy/sell prices). Full economic *design* lives in [Economy](Economy); how an operator actually uses this surface is on [Admin Dashboard](Admin-Dashboard).

The admin surface serves **its own static single-page app** (a separate build output from the player dashboard, so no admin code ships to players) and has **its own Discord login**: its own `/auth/discord/login` and `/auth/discord/callback` routes, its own session cookie scoped to the admin hostname, and its own registered Discord redirect URI (`<ADMIN_BASE_URL>/auth/discord/callback`, an additional callback on the same Discord application). Every call the admin page makes is same-origin, so there is no CORS surface at all. See [Decisions](Decisions) #18 for why it moved off a shared origin, and [Self-Hosting](Self-Hosting) for the three things an operator must do to expose it.

**Access control:** `.env` holds an allowlist of admin Discord user IDs (`ADMIN_DISCORD_IDS`, comma-separated) — not usernames, since Discord usernames are released and re-claimable, and matching on a username would let an unrelated player inherit admin access by claiming a renamed admin's old handle (see [Decisions](Decisions) #16a). Someone who completes the admin origin's Discord login and whose Discord user ID is on that list gets admin access; everyone else is refused regardless of what they try to access. It's the same Discord application and the same allowlist check as the player side, but a separate login flow and session on the admin origin — a player session grants nothing there. An empty allowlist disables admin access entirely. The allowlist is loaded once at startup and checked fresh per request against that in-memory set; being on it is sufficient by itself, no further activation step — see [Decisions](Decisions) #16.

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
  vouchedBy: string                // "client", "server:<id>" or "vault" (shop)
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

Illustration of what the schema can express: a ruleset could allow `Weapon > Sword/Axe/Bow`, deny `Weapon > Rifle/Pistol` outright (no native equivalent, and it's the platform's explicit design intent — see [Vision](Vision)), allow `BuildingBlock > *`, and cap `Weapon` tier at 7 (no importing a tier-10 endgame legendary as a day-one item).

The vault checks `allowed`, `maxTier` and the subcategory lists. `translation` is stored but not read. The planned translation is one table per game into a shared item list ([Decisions](Decisions) #20).

**What Phase 1 actually ships for Minecraft** is simpler: every category the catalog covers (`Weapon`, `Tool`, `Armor`, `Material`, `BuildingBlock`) is allowed with a tier cap of 10 — effectively uncapped, with no per-subcategory lists yet. What really limits an import is the item catalog: the vault refuses any native item that has no `GameItemMapping` row (see below), and the [Admin Backend](#admin-backend) is how an operator widens or narrows that set.

### Session / Checkout

```
CheckoutSession {
  id: uuid
  playerId: uuid
  gameId: string
  itemIds: uuid[]           // canonical items included in this session
  startedAt, lastHeartbeatAt, endedAt
  status: enum              // Active, Reconciled, Abandoned
  claimId: string (optional) // set by the one game client that claimed it
}
```

### Wallet and VaultCapacity

Vault currency (coins) is deliberately **not** a `CanonicalItem` — it's an abstract balance, not a stackable item, so it never occupies a vault slot. Full economic design (default slot count, expansion pricing, shop/auction rules) lives in [Economy](Economy); this is just the data shape.

```
Wallet {
  playerId: uuid
  balance: int64            // vault coins, always >= 0
}

VaultCapacity {
  playerId: uuid
  slots: int                // total slots purchased; starts at a default (see Economy)
}
```

A player's slot usage is their count of distinct `CanonicalItem` rows in `Stored`/`CheckedOut` state — one stack of 64 diamonds and one stack of 1 each cost a single slot, matching a native game inventory's stack-slot model. Any operation that would add a new stored item (import, checkout return, shop purchase) must check usage against `VaultCapacity.slots` first and reject if it would exceed it. An import that adds to a stack which was checked out after the preview is still accepted, so a full vault can briefly hold one extra row, and stacks never merge across games or across who vouched for them (bought and imported ones stay apart).

### EconomyConfig and ShopListing

Instance-wide, operator-editable via the [Admin Backend](#admin-backend) above — not per-player, not hardcoded into adapter code. Single row for the global slot economy; one `ShopListing` row per sellable item per game.

```
EconomyConfig {
  startingSlots: int         // default VaultCapacity.slots for a new player (default 25)
  slotsPerBand: int          // how many slots one expansion purchase adds (default 5)
  bandBaseCost: int          // coins for the first band (default 50)
  bandGrowthPercent: int     // each later band costs this % more than the last (default 15)
  maxSlots: int              // hard ceiling (default 1000); must be >= startingSlots
}

ShopListing {
  gameId: string
  category: enum
  subcategory: string
  sellPrice: int              // coins paid to the player; >= 0
  buyPrice: int                // coins charged to the player; always > sellPrice
}
```

Both price rules are enforced twice — by the admin API (a bad edit is rejected with a clear message) and by database `CHECK` constraints — so a listing can never pay out negative coins or let a round trip (sell then buy back) make a profit.

### GameItemMapping (the item catalog)

The vault-side catalog that decides what a game's native items become. One row per native item the vault will accept, per game — it's what makes import "governed": an item with no mapping is refused as unsupported. Operator-editable via the [Admin Backend](#admin-backend), seeded with a default set per adapter.

```
GameItemMapping {
  gameId: string
  nativeItemId: string        // e.g. "minecraft:diamond_pickaxe"; unique per game
  category: enum
  subcategory: string         // (category, subcategory, material) is unique per game
  baseTier: int (1-10)        // coarse power/rarity band; validated 1-10 by the admin API
  material: string (optional)
  element: string (optional)
  maxDurability: int (optional)
}
```

The tier of an imported item is computed **vault-side at import time** (never by the adapter) as `min(10, baseTier + floor(sum(enchantmentLevels) / 2))`, with each enchantment's contribution clamped so the total can never overshoot the cap; the real levels are recorded in the item's `tags`; only the tier calculation is capped. Minecraft's shipped seed has 211 mappings: tools/weapons/armor follow the real tech ladder, and 161 materials/blocks are tiered from their sell price by a documented log formula (see the migration comments in the repo, `vault/internal/migrations/sql/`).

## 4. Checkout flow (the core loop)

1. Player logs into the web dashboard via Discord OAuth.
2. Player picks a destination game (for now only the game an item came from; [Decisions](Decisions) #34, enforced since `v0.2.0`). Dashboard calls the vault for that game's `ImportRule` set and evaluates every `Stored` item the player owns, marking each eligible/ineligible with a human-readable reason ("tier too high," "category not accepted," etc.) — this satisfies the "show me what could work before I commit" UX from the interview.
3. Player selects which eligible items to bring. Vault creates a `CheckoutSession`, and flips those items to `CheckedOut`. No separate session token is issued; later calls use the player's session or adapter token.
4. Player launches the game. The adapter mod authenticates the player (Discord-linked account) against the vault API, reads the active session (the vault names the native item for each), claims the session, and only then gives the items in-game. The vault lets only one game client claim a session. Phase 1's Minecraft mod does this from its [Checkout tab](Minecraft-Adapter#checkout) and closes the session as soon as the items are given.
5. While the session is active, the adapter periodically (e.g., every 60s) reports a heartbeat + current item state (durability, consumed, quantity changes) back to the vault. This is the anti-dupe backbone: the vault always knows which items are "hot" and where. Only the client that claimed a session can change its items with a heartbeat, and a report never raises an item's durability.
6. On logout, the adapter sends a final reconciliation: what's left, in what state. Vault updates the canonical records and flips them back to `Stored` (or `Consumed`/`Locked` as appropriate).
7. **Crash/abandon case:** if heartbeats stop without a clean reconciliation, the vault does **not** guess. A background sweeper (every 60 seconds) judges each `Active` session by two independent rules:
   - **A session that has heartbeated at least once** and then goes quiet for **5 minutes** is marked `Abandoned` and its items flip to `Locked` — not back to `Stored`, and not left `CheckedOut`. They were live in a game the vault lost contact with, so their true state is unknown; locked items are excluded from any new checkout until a manual reconciliation step runs (the claiming client's late report also settles them). Losing convenience temporarily is an acceptable trade for never risking a dupe.
   - **A session that has never heartbeated** — in Phase 1, typically a checkout started from the dashboard and never claimed in a game — is only judged stale after **1 hour**, and on the assumption that it never handed anything to a live game, its items go straight back to `Stored` instead of `Locked`. The mod claims the session before its first give, which counts as a heartbeat.

   A vault restart doesn't manufacture false positives: the vault can't tell "the game died" from "the vault was down", so for one heartbeat window after each start it measures silence from its own start time. An admin returns or discards a `Locked` item on the admin site. An item an adapter reports as `unconfirmed` on reconcile is also Locked, as is an import or sale whose removal from the game could not be confirmed. That is the recovery design for now — see [Decisions](Decisions) #28.

   The client side has a matching duty: an adapter must remember a claim that has started (surviving a crash and restart) so it can never hand the same session's items out twice, and must be able to finish telling the vault afterwards. The Minecraft adapter does both — see [Minecraft Adapter](Minecraft-Adapter#checkout).

## 5. Hosting / self-hosting model

Confirmed decision: **self-hostable from day one**, but scoped narrowly for MVP — each community runs one independent vault instance; there is **no cross-instance federation** (no item transfer between two different communities' vaults) at MVP. That's a meaningfully different, much harder problem — it requires signed item provenance and trust between operators, similar to what OpenSimulator's Hypergrid does for avatar/inventory travel between independently-run servers. Hypergrid is the right long-term reference to study, but building single-instance self-hosting first and deferring federation avoids taking on that trust/provenance problem before the core translation layer even works.

Practical implications for "not a weekend project to set up":
- The vault ships as a single self-contained Go binary in a Docker image, run with the repo's one-file `docker-compose.yml`. The player dashboard and the admin app are both embedded in that binary — no separate web server or Node process.
- Storage is embedded SQLite, kept on a Docker volume — no separate database server. SQLite is the only supported store today; a Postgres option remains a possible future addition, not something that exists yet.
- One `.env` is the only required configuration: `DISCORD_CLIENT_ID`, `DISCORD_CLIENT_SECRET`, `BASE_URL`, and `ADMIN_BASE_URL` (required even for local-only use, since it's baked into the admin login's redirect URI). Everything else is optional: `PORT` (default 8080), `ADMIN_PORT` (8081), `DB_PATH`, `ADMIN_DISCORD_IDS`, and the two [proxy settings](Self-Hosting#putting-it-on-the-internet) `CLIENT_IP_HEADER` and `PLAYER_PUBLISH`.
- Database schema and seed-data changes ship as numbered migrations that run automatically on startup. They're tracked by number, not content, so an edit to a migration that has already been applied would never reach an existing database — a change to an already-shipped one goes in a new migration instead. See [Self-Hosting](Self-Hosting#upgrading) for what that means when you upgrade.
- The Minecraft mod is published on the repository's [Releases page](https://github.com/nate-griff/MMO-CPG/releases); mod platforms such as Modrinth or CurseForge are a possible later step. It just needs the vault's URL configured.
- The [Admin Backend](#admin-backend) is unreachable by default and takes three deliberate steps to expose: set `ADMIN_BASE_URL` to its own public origin, register its callback as a second Discord redirect URI, and point a reverse proxy at `ADMIN_PORT`. Skip any one and it stays private to the host — there's no partial or degraded state. Details on [Self-Hosting](Self-Hosting).
- The vault itself never speaks TLS on either listener (it serves plain HTTP, with HTTP/2 cleartext available); a public instance terminates TLS at a reverse proxy in front of it.

**Distributed community server hosting is a different axis from federation, and doesn't change this decision.** Federation (above) is about multiple independent *vault* instances trusting each other and moving items between them — still explicitly not planned. Community server hosting ([Roadmap](Roadmap) Phase 5.5) is about the *game* servers sitting behind a single vault instance — a Minecraft or Rust dedicated server, say — being run by community volunteers instead of the maintainer, proxied so a hoster's own IP isn't exposed, and attributed to a Discord identity for accountability. There is still exactly one vault in that picture (the official instance, or a self-hoster's fully independent instance for their own LAN party — never both networked together); only game-server compute is distributed, never item custody. See [Economy](Economy) and [Decisions](Decisions) for the open questions this still needs to answer (proxy mechanism, community standards, attribution model).

## 6. API sketch (vault service, REST)

As shipped in `v0.2.0`, with the `v0.3.0` additions marked. Everything under `/api` other than the unauthenticated exceptions is guarded: it accepts either a dashboard session cookie or an adapter token (the credential a linked mod holds), or a game server's credential for a player who approved it. Managing the account is the exception: confirming a link, unlinking games and buying vault slots need a dashboard sign-in. An adapter token stops working when it is revoked or after 90 days unused. A token works for one game only: another game's routes and sessions answer `403`, while whole-vault reads stay open and the dashboard is not limited.

```
GET    /healthz                                  # liveness

# Login (dashboard)
GET    /auth/discord/login                       # start Discord OAuth
GET    /auth/discord/callback                    # OAuth return
POST   /auth/logout

# Device linking (a mod links itself to a player) — unauthenticated by design
POST   /api/adapter/link/start                   # mod requests a one-time code (IP rate-limited)
                                                 #   takes {gameId} (none means minecraft)
POST   /api/adapter/link/poll                    # mod polls until the code is confirmed; code travels
                                                 #   in the body, never the URL
GET    /api/shop/{gameId}                        # public price list for a game
GET    /api/mods/{gameId}                        # public: which mods are refused (v0.3.0)

# Guarded (session cookie or adapter token)
POST   /api/players/me/link-device               # dashboard confirms a mod's code (dashboard sign-in only)
POST   /api/players/me/adapter-tokens/revoke     # unlink all games (dashboard sign-in only)
GET    /api/players/me                           # current player profile
GET    /api/players/me/items                     # owned CanonicalItems; ?gameId= adds the native item id (v0.3.0)
POST   /api/players/me/items/import              # adapter reports native items; vault mints CanonicalItems
POST   /api/players/me/items/import/preview      # which stacks the vault would accept, before any are removed
GET    /api/players/me/wallet                    # coin balance
GET    /api/players/me/vault-capacity            # slots used / total
POST   /api/players/me/vault-capacity/purchase   # buy more slots with coins (dashboard sign-in only)
GET    /api/players/me/sessions/active           # the player's active checkout session, if any
POST   /api/games/{gameId}/eligibility           # which items would a game accept, and why not
POST   /api/sessions                             # create a CheckoutSession
GET    /api/sessions/{id}                        # session + items
POST   /api/sessions/{id}/claim                  # adapter claims the session before its first give
POST   /api/sessions/{id}/heartbeat              # keeps the session alive; takes claimId and item state
POST   /api/sessions/{id}/reconcile              # adapter reports final state, closes the session
POST   /api/shop/{gameId}/buy                    # spend coins on a listed resource
POST   /api/shop/{gameId}/sell                   # sell a resource held in the vault
                                                 #   (only goods that came from that game)
POST   /api/shop/{gameId}/sell-direct            # sell straight from the game inventory

# Added in v0.2.0
POST   /api/players/me/items/import/hold         # record a removal the adapter could not confirm
POST   /api/players/me/link-device/preview       # what a code would link (dashboard only)
GET    /api/players/me/links                     # linked game servers (dashboard only)
DELETE /api/players/me/links/{serverId}          # remove one (dashboard only)

# A game server, with its own credential
POST   /api/server/link/start                    # ask for a code for one of its players
POST   /api/server/link/poll                     # wait for the player to approve it
GET    /api/server/players/{subjectId}           # is this player linked
POST   /api/server/players/{subjectId}/unlink    # drop the link
```

Request bodies are capped at 1 MiB on every route, and one import request carries at most 64 items. `reconcile` answers distinguishably so an adapter knows whether to keep retrying: `200` (closed — including an already-closed session, so replays are safe), `404` (no such session — nothing to retry), and `409`, which has **two causes told apart by the response body**: a JSON body whose `error` says the session *was abandoned* (the sweeper closed it — nothing to retry), versus a plain-text "one or more items are no longer checked out" (the session is still `Active`; the report didn't match the vault's item state and was rolled back). An adapter must not treat every `409` as terminal. (Auction house endpoints deliberately omitted — unscheduled backlog item, see [Roadmap](Roadmap) Phase 6 and [Economy](Economy).)

Since `v0.2.0`, import, `buy`, `sell` and `sell-direct` accept an `Idempotency-Key` header (16 to 64 letters, digits or hyphens). A retry with the same key and body acts once and gets the same answer, and a key reused for anything else gets `409`. A vault that supports this says so with `X-Request-Keys`.

Adapters use a small subset of these — linking, import, item listing, sessions, wallet, and shop; the dashboard uses the rest. Keeping that boundary narrow means a new adapter is a small, well-defined integration surface.

### Admin API sketch (separate origin, admin-only)

```
GET  /admin/economy-config                       # current EconomyConfig
PUT  /admin/economy-config                       # update it
GET  /admin/game-item-mappings/{gameId}          # a game's item catalog (GameItemMapping rows)
PUT  /admin/game-item-mappings/{gameId}          # replace it
GET  /admin/shop/{gameId}                        # a game's ShopListing rows
PUT  /admin/shop/{gameId}                        # replace them
GET  /admin/locked-items                         # items the vault could not account for
POST /admin/locked-items/{id}/resolve            # return to the vault, or discard
GET  /admin/servers                              # game servers
POST /admin/servers                              # add one; the secret is returned once
POST /admin/servers/{id}/rotate                  # new secret, players stay linked
POST /admin/servers/{id}/revoke                  # end the server and its approvals
GET  /admin/mods/{gameId}                        # mods the game's mod refuses (v0.3.0)
POST /admin/mods/{gameId}/{modId}/unblock        # unblock one, at the players' risk
POST /admin/mods/{gameId}/{modId}/block          # block it again
```

Served only on the admin listener, behind the admin origin's own Discord login and the `ADMIN_DISCORD_IDS` allowlist (see [Admin Backend](#admin-backend)). The two `PUT`s that take a list are **full replaces**: the whole submitted set is validated first (a tier outside 1–10, a negative price, or a sell price at or above its buy price rejects the entire request untouched) and then swapped in one transaction. A save built on an older copy of the list is refused with `409` (`ETag` and `If-Match`; the economy config too); a `PUT` without `If-Match` still overwrites. See [Admin Dashboard](Admin-Dashboard#editing-safely).

## 7. Trade-offs made explicit

| Decision | Chosen | Alternative | Why |
|---|---|---|---|
| Sync frequency | Periodic heartbeat (~60s) + explicit reconcile | True real-time sync | Real-time is safer but far more engineering for MVP; heartbeat is a reasonable middle ground against crash-duping |
| Translation | Category rules, plus one reviewed table per game into a shared item list | Hand-authored 1:1 table per item pair | One table per game grows with the number of games; pair tables grow with its square ([Decisions](Decisions) #20) |
| Storage | SQLite | Postgres | Zero-dependency self-hosting beats marginal scale headroom nobody needs yet. Postgres support is a possible later addition |
| Federation | Single-instance only for MVP | Cross-instance (Hypergrid-style) federation | Federation adds a trust/provenance problem on top of an already-hard anti-dupe problem; sequence them |
| Custody backend | Plain relational DB | Blockchain/NFT (e.g. ERC-6551) | A DB gives the custody guarantee needed with far less complexity. Blockchain and NFTs are ruled out: the vault database is the only record of ownership |

## 8. What to revisit as this grows

- Federation across independently-run vault instances (Hypergrid-style), once single-instance self-hosting and the translation layer are proven.
- Real-time (rather than heartbeat) sync, if crash/dupe incidents in practice show heartbeat isn't tight enough.
- Avatar portability (Ready Player Me or VRM/glTF) — deliberately out of scope until item interop actually works end-to-end.
- Exact currency exchange rates and shop prices between games — the `Wallet`/`VaultCapacity` mechanism itself ships early (Phase 0.5, see [Economy](Economy)), but real per-game numbers need actual category/tier data from early adapters before they can be balanced sensibly.
- Moving off SQLite to Postgres-by-default if a self-hosted instance's community grows past what SQLite comfortably handles.
