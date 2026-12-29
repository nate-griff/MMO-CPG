# MMO CPG — Architecture

## 1. Requirements

**Functional**
- A player's items exist independently of any one game.
- A player checks out some of them for a game; only those are usable in that session.
- A game accepts only items its adapter and the vault allow (category, subcategory, tier).
- Changes during a session (durability, consumption, quantity) reconcile back to the vault.
- An item is never usable in two places at once. See the [item custody rules](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-item-custody-rules-design.md), which also list where the code falls short.
- One Discord login covers the dashboard and every game.
- **Multiplayer is not required.** A singleplayer world is a valid adapter target.

**Non-functional**
- Self-hostable, close to "run one command".
- Built for one community and about 50 concurrent players.
- Anti-duplication beats speed.
- Few moving parts; this is a solo project.
- The admin surface is separate from the player surface.

**Constraints:** no help from game studios (everything is a mod), and no blockchain or NFTs.

## 2. High-level design

```
              ┌──────────────────────────┐
              │      Web Dashboard       │   Discord login
              └────────────┬─────────────┘
                           │ HTTPS/REST
                           ▼
              ┌───────────────────────────┐
              │       Vault Service       │
              │ items, import rules,      │
              │ sessions, identity        │
              └──┬─────────────────────┬──┘
                 │     adapter API     │
        ┌────────▼──────────┐   ┌──────▼─────────────┐
        │ Minecraft Adapter │   │  Stardew Adapter   │
        │ (Fabric mod)      │   │  (SMAPI, early)    │
        └───────────────────┘   └────────────────────┘
```

The vault is the single source of truth. Adapters are thin: they ask what to give the player, render it natively and report what changed. Eligibility and translation rules live in the vault.

An adapter can run two ways:
- **On a game server** (a Fabric server, later a Rust plugin), talking to the vault from the server.
- **In the player's own game** (singleplayer Minecraft, Stardew), with no hosting needed.

Minecraft does both ([Decisions](Decisions) #17).

### Admin Backend

A second listener (`ADMIN_PORT`) on its own origin (`ADMIN_BASE_URL`), so it can stay unreachable from the internet. It serves its own single-page app, so no admin code ships to players, and has its own Discord login and session cookie. A player session grants nothing there, and every call is same-origin.

Access is an allowlist of Discord user IDs, `ADMIN_DISCORD_IDS`, read once at startup and checked on every request. IDs are used because usernames can be re-claimed ([Decisions](Decisions) #16a). An empty list disables admin access.

Usage is on [Admin Dashboard](Admin-Dashboard); exposing it is on [Self-Hosting](Self-Hosting#exposing-the-admin-surface).

## 3. Data model

### CanonicalItem

```
CanonicalItem {
  id, ownerId: uuid
  category: enum                 // Weapon, Armor, Tool, Material, Consumable,
                                 // BuildingBlock, Currency, Cosmetic, Special
  subcategory: string            // "Sword", "Pickaxe", ...
  tier: int (1-10)
  material, element: string (optional)
  stats: { power, durability, defense: float (optional, 0.0-1.0) }
  quantity: int
  originGame, originItemId: string
  tags: string[]                 // free-form, for edge cases such as enchantments
  vouchedBy: string              // "client", "server:<id>" or "vault" (shop)
  vaultState: enum               // Stored, CheckedOut, Consumed, Locked
}
```

### ImportRule

One per game and category.

```
ImportRule {
  gameId, category
  allowed: bool
  subcategoryAllowlist, subcategoryDenylist: string[] (optional)
  maxTier: int (optional)
  translation                    // stored, not read yet
}
```

For example, a game could allow swords, deny rifles and cap weapons at tier 7. Today Minecraft allows `Weapon`, `Tool`, `Armor`, `Material` and `BuildingBlock` up to tier 10, so the item catalog is what really limits imports. Translation will be one table per game into a shared item list ([Decisions](Decisions) #20).

### CheckoutSession

```
CheckoutSession {
  id, playerId: uuid
  gameId: string
  itemIds: uuid[]
  startedAt, lastHeartbeatAt, endedAt
  status: enum                   // Active, Reconciled, Abandoned
  claimId: string (optional)     // the one game client that claimed it
}
```

### Wallet and VaultCapacity

```
Wallet        { playerId, balance: int64 (>= 0) }
VaultCapacity { playerId, slots: int }
```

Coins are a balance, not an item, so they take no slot. Each distinct stored or checked-out item row uses one slot, whatever its quantity. Adding a row is refused when the vault is full, except an import onto a stack checked out after its preview. Stacks never merge across games or across who vouched for them.

### EconomyConfig and ShopListing

Both are operator-editable. There is one `EconomyConfig`, and one `ShopListing` per sellable item per game.

```
EconomyConfig { startingSlots: 25, slotsPerBand: 5, bandBaseCost: 50,
                bandGrowthPercent: 15, maxSlots: 1000 }
ShopListing   { gameId, category, subcategory,
                sellPrice (>= 0), buyPrice (> sellPrice) }
```

The admin API and database constraints both enforce the price rules.

### GameItemMapping (the item catalog)

One row per native item a game may import. An item with no row is refused.

```
GameItemMapping {
  gameId, nativeItemId           // unique per game
  category, subcategory, material (optional)   // unique together per game
  baseTier: int (1-10)
  element: string (optional)
  maxDurability: int (optional)
}
```

The vault computes an imported item's tier: `min(10, baseTier + floor(sum(enchantmentLevels) / 2))`. The real enchantment levels are kept in `tags`. Minecraft ships 211 mappings: tools, weapons and armor follow the game's tech ladder, and 161 materials and blocks are tiered from their sell price.

## 4. Checkout flow

1. The player logs into the dashboard with Discord.
2. They pick a game, for now only the one an item came from ([Decisions](Decisions) #34). The vault marks each stored item eligible or not, with a reason.
3. They choose items. The vault creates a session and marks them `CheckedOut`.
4. The mod reads the active session, claims it, and only then gives the items. Only one game client can claim a session. The Minecraft mod can also [start the session itself](Minecraft-Adapter#checkout), and closes it once the items are given.
5. While a session is active, the mod sends heartbeats (about every 60s) with item state. Only the claiming client can change the items, and durability never goes up.
6. At the end the mod reconciles, and items return to `Stored`, `Consumed` or `Locked`.

**Crashes and abandoned sessions.** The vault never guesses. A sweeper runs every 60 seconds:

- A session that has sent a heartbeat, then goes quiet for **5 minutes**, is `Abandoned` and its items `Locked`, because their state is unknown. Claiming counts as a heartbeat. The claiming client's late report can still settle them.
- A session that was never claimed is closed after **1 hour** and its items go back to `Stored`.

For 5 minutes after the vault starts, silence is measured from startup, so downtime does not lock anything. Items are also `Locked` when a removal or delivery could not be confirmed. An admin returns or discards them ([Decisions](Decisions) #28).

An adapter must remember a claim across crashes so it never hands out a session twice, and must be able to report it afterwards.

## 5. Hosting / self-hosting model

Each community runs one independent vault. There is **no federation**: moving items between vaults needs signed provenance and trust between operators (OpenSimulator's Hypergrid is the reference to study), and that waits until the core works.

- One Go binary in a Docker image, with both web apps embedded.
- SQLite on a Docker volume. It is the only supported store.
- One `.env` file configures it.
- Numbered migrations run at startup. A shipped migration is never edited.
- The vault serves plain HTTP (including h2c); TLS is a reverse proxy's job.

Setup is on [Self-Hosting](Self-Hosting).

Community-hosted **game servers** ([Roadmap](Roadmap) Phase 5.5) are a different thing from federation: many game servers, still one vault.

## 6. API sketch

As of `v0.3.0`. Unless marked otherwise, `/api` routes accept a dashboard session, a linked mod's token, or a game server's credential for a player who approved it. A token works for one game: another game's routes answer `403`, though whole-vault reads stay open. Tokens expire after 90 days unused.

```
GET    /healthz
GET    /auth/discord/login | /auth/discord/callback
POST   /auth/logout

# No sign-in
POST   /api/adapter/link/start          # mod asks for a code; rate-limited; {gameId}
POST   /api/adapter/link/poll
GET    /api/shop/{gameId}               # price list
GET    /api/mods/{gameId}               # refused mods

# Player
GET    /api/players/me
GET    /api/players/me/items            # ?gameId= adds native item ids
GET    /api/players/me/wallet
GET    /api/players/me/vault-capacity
GET    /api/players/me/sessions/active
POST   /api/players/me/items/import/preview
POST   /api/players/me/items/import
POST   /api/players/me/items/import/hold   # a removal the adapter could not confirm
POST   /api/games/{gameId}/eligibility
POST   /api/sessions
GET    /api/sessions/{id}
POST   /api/sessions/{id}/claim | heartbeat | reconcile
POST   /api/shop/{gameId}/buy
POST   /api/shop/{gameId}/sell          # from the vault, same game's goods only
POST   /api/shop/{gameId}/sell-direct   # from the game inventory

# Dashboard sign-in only
POST   /api/players/me/link-device
POST   /api/players/me/link-device/preview
GET    /api/players/me/links
DELETE /api/players/me/links/{serverId}
POST   /api/players/me/adapter-tokens/revoke
POST   /api/players/me/vault-capacity/purchase

# Game server credential
POST   /api/server/link/start | poll
GET    /api/server/players/{subjectId}
POST   /api/server/players/{subjectId}/unlink
```

- Bodies are capped at 1 MiB, and an import at 64 items.
- Import, `buy`, `sell` and `sell-direct` accept an `Idempotency-Key` header (16 to 64 letters, digits or hyphens). A retry with the same key and body acts once; reusing a key for something else gets `409`. A vault that supports this sends `X-Request-Keys`.
- `reconcile` answers `200` (closed, safe to replay), `404` (no such session) or `409`. A `409` is final only if its JSON `error` says the session was abandoned; a plain-text "items are no longer checked out" means the session is still active and the report was rolled back.

### Admin API (admin listener only)

```
GET | PUT  /admin/economy-config
GET | PUT  /admin/game-item-mappings/{gameId}
GET | PUT  /admin/shop/{gameId}
GET        /admin/locked-items
POST       /admin/locked-items/{id}/resolve
GET | POST /admin/servers
POST       /admin/servers/{id}/rotate | revoke
GET        /admin/mods/{gameId}
POST       /admin/mods/{gameId}/{modId}/unblock | block
```

The list `PUT`s replace the whole list in one transaction, after validating all of it. A save with a stale `If-Match` gets `409`; one without `If-Match` overwrites.

## 7. Trade-offs

| Decision | Chosen | Instead of | Why |
|---|---|---|---|
| Sync | Heartbeat plus reconcile | Real-time sync | Much less engineering, still guards against duping |
| Translation | Category rules plus one table per game | A table per pair of games | Grows with the number of games, not its square |
| Storage | SQLite | Postgres | No dependencies for self-hosters |
| Federation | None | Cross-instance | Trust problem on top of an unsolved one |
| Custody | Relational database | Blockchain/NFT | Same guarantee, far simpler |

## 8. To revisit later

- Federation between vaults.
- Real-time sync, if heartbeats prove too loose.
- Postgres, if a community outgrows SQLite.
- Cross-game rates and prices beyond the crops already priced.
- Avatar portability.
