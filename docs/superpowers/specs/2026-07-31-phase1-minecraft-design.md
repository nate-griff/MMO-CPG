# Phase 1 — Minecraft: Vault Round-Trip — Implementation Design

Design spec for the [Roadmap](https://github.com/nate-griff/MMO-CPG/wiki/Roadmap) Phase 1 build-out (tracked under milestone "Phase 1 - Minecraft: Vault Round-Trip", issue [#11](https://github.com/nate-griff/MMO-CPG/issues/11) for the resource shop). Turns [Architecture](https://github.com/nate-griff/MMO-CPG/wiki/Architecture)'s checkout flow and `CanonicalItem`/`ImportRule` schema (shipped inert in Phase 0) into a working round-trip against a real game, and gives Phase 0.5's `Wallet`/`VaultCapacity`/Admin Backend their first real spender: Minecraft's resource shop.

Client-side choices here (account linking, native vault UI) are made deliberately reusable by [Phase 1.5](https://github.com/nate-griff/MMO-CPG/wiki/Roadmap#phase-15--minecraft-server-side-vault-deployment), which layers server-authoritative trust on top of the same mod rather than replacing it — see each section's "Carries to Phase 1.5" note.

## Scope

In scope:

- Fabric mod, client-embedded, singleplayer. Java, targeting the latest stable Minecraft Java Edition release at implementation time (verify the current version and matching JDK/Fabric Loader requirement when scaffolding — not pinned here, since any version named today would likely be stale before implementation starts).
- Adapter bearer-token auth (`adapter_tokens`) plus a device-code linking flow (`device_links`), so the mod can authenticate as a vault player without a browser embed.
- A vault-side Minecraft item catalog (`game_item_mappings`) mapping native items to canonical `category`/`subcategory`/`baseTier`/`material`/`element`/`maxDurability`, covering tools, weapons, armor, materials, and building blocks.
- An import endpoint that mints `CanonicalItem` rows from raw native item reports (tier computed from base tech-tier + enchantment bonus).
- A real implementation of Architecture's checkout flow (session create → claim → heartbeat → reconcile) against the existing-but-unused `checkout_sessions` table, plus a first pass at crash/abandon timeout handling.
- Minecraft resource shop: `shop_listings` schema, buy/sell endpoints, admin CRUD, default allowlist.
- Fabric mod native UI (a real `Screen`, not a chat-command stopgap) covering link, vault browse, import, checkout/claim, and shop.
- Dashboard: real categorized items view, a device-link page, a checkout page, a shop page.

Explicitly out of scope (deferred):

- Anything server-side (dedicated Minecraft server, vanilla-client support, chest/chat GUI) — that's Phase 1.5 entirely.
- Cross-game currency conversion (coins ↔ a game's native currency) — Phase 4, and moot anyway since vanilla Minecraft has no meaningful native currency.
- `import_rules` admin CRUD — rows are seeded by migration for Minecraft's own categories (round-trip only, no second game yet); an admin UI for retuning them is deferred until a second game's rules make that operation routine (Phase 2+).
- Full crash/abandon reconciliation UX (manual review tooling) — Decision #C, still deferred to Phase 5. Phase 1 only adds the mechanical timeout→`Locked` flip.
- `power`/`defense` stat balancing — Phase 1 populates `stats.durability` where the native item has it, and leaves `power`/`defense` unset. Balancing those curves needs real cross-game data this phase doesn't have yet.
- Potions, food, written books, spawn eggs, and other NBT-heavy non-equipment items.

## Data model

New migration `vault/internal/migrations/sql/00003_phase1_minecraft.sql`, additive only:

```sql
CREATE TABLE adapter_tokens (
    token_hash TEXT PRIMARY KEY,       -- SHA-256 of the bearer token; raw token never stored
    player_id TEXT NOT NULL REFERENCES players(id),
    label TEXT NOT NULL DEFAULT '',    -- e.g. "Minecraft mod", shown on the dashboard's linked-devices list
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_used_at TIMESTAMP,
    revoked_at TIMESTAMP
);
CREATE INDEX adapter_tokens_player_idx ON adapter_tokens(player_id);

CREATE TABLE device_links (
    code TEXT PRIMARY KEY,             -- random, high-entropy, single-use
    player_id TEXT REFERENCES players(id),   -- NULL until confirmed on the dashboard
    status TEXT NOT NULL DEFAULT 'Pending',  -- Pending, Confirmed, Claimed, Expired
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMP NOT NULL
);

CREATE TABLE game_item_mappings (
    id TEXT PRIMARY KEY,
    game_id TEXT NOT NULL,
    native_item_id TEXT NOT NULL,      -- e.g. "minecraft:diamond_sword"
    category TEXT NOT NULL,
    subcategory TEXT NOT NULL,
    base_tier INTEGER NOT NULL,
    material TEXT,
    element TEXT,
    max_durability INTEGER,            -- NULL for stackable materials/blocks
    UNIQUE(game_id, native_item_id)
);
-- Also the lookup path for the reverse (claim) direction: given
-- (game_id, category, subcategory, material), find the native_item_id to
-- spawn. Minecraft's own naming (material_subcategory, e.g. diamond_sword)
-- makes this pairing naturally unique, so no separate translation table is
-- needed here — see "Claim / reverse translation" below.
-- COALESCE, not a bare column list: SQLite treats every NULL as distinct in
-- a UNIQUE index, so two materials-category rows that both happen to have a
-- NULL `material` (e.g. two differently-subcategoried blocks) wouldn't
-- actually be enforced unique without it.
CREATE UNIQUE INDEX game_item_mappings_reverse_idx
    ON game_item_mappings(game_id, category, subcategory, COALESCE(material, ''));

CREATE TABLE shop_listings (
    id TEXT PRIMARY KEY,
    game_id TEXT NOT NULL,
    category TEXT NOT NULL,
    subcategory TEXT NOT NULL,
    sell_price INTEGER NOT NULL,       -- coins paid to the player
    buy_price INTEGER NOT NULL CHECK (buy_price > sell_price),
    UNIQUE(game_id, subcategory)
);

-- Seed Minecraft's ImportRule set: round-trip only in Phase 1 (Minecraft is
-- both origin and destination), so every category it can produce is allowed
-- back into it, uncapped. A category with no row here is denied by default
-- (see "ImportRule default" below) — this table makes that explicit rather
-- than implicit.
INSERT INTO import_rules (id, game_id, category, allowed, max_tier) VALUES
    (lower(hex(randomblob(16))), 'minecraft', 'Weapon', 1, 10),
    (lower(hex(randomblob(16))), 'minecraft', 'Tool', 1, 10),
    (lower(hex(randomblob(16))), 'minecraft', 'Armor', 1, 10),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 1, 10),
    (lower(hex(randomblob(16))), 'minecraft', 'BuildingBlock', 1, 10);
```

`adapter_tokens` stores only a hash, matching how `sessions` already isn't the place to keep long-lived secrets in plaintext. `device_links.code` needs no separate "poll token" — Phase 1's threat model (small, self-hosted, ~10-minute TTL, single-use) doesn't need the full OAuth device-flow's separate `device_code`/`user_code` split; one random code serves both display and poll.

**`ImportRule` default clarified:** Architecture's sketch didn't specify what happens when no `ImportRule` row exists for a `(gameId, category)` pair. This spec makes it explicit: **no row means denied.** The seed data above is what makes Minecraft's own five categories importable back into itself; a category with no seeded row (there are none outside the five above, per this phase's scope) would be rejected by the eligibility check.

## Auth: device-code linking

**Carries to Phase 1.5:** this is the same mechanism Decisions #K already leans toward for vanilla-client linking (`/vault link` command, code confirmed on the dashboard) — Phase 1.5 reuses `device_links` and the confirm endpoint unchanged, just triggered from a server-side chat command instead of the mod's UI.

1. Mod calls `POST /api/adapter/link/start` (unauthenticated). Vault creates a `device_links` row, `status='Pending'`, `expires_at = now + 10m`, returns `{code, expiresAt}`.
2. Mod displays the code in its UI (see below) with instructions to visit the dashboard's new `/link` page.
3. Player, already Discord-logged-in on the dashboard, enters the code. Dashboard calls `POST /api/players/me/link-device {code}` (existing cookie-session auth). Vault validates the code is `Pending` and unexpired, sets `player_id`, flips to `Confirmed`.
4. Mod polls `GET /api/adapter/link/poll?code=...` every ~3s. `Pending`/`Confirmed`-but-not-yet-fetched → `202 {status:"pending"}`. First poll after `Confirmed`: vault mints a new `adapter_tokens` row (256-bit random token), flips `device_links.status='Claimed'`, returns `{token, playerId}` **once**. Any poll after that (or on an already-`Claimed`/`Expired` code) returns `410 Gone` — the code is single-use.
5. Mod persists the token to its own config directory (e.g. `.minecraft/config/mmocpg/adapter-token.json`) and sends it as `Authorization: Bearer <token>` on every subsequent call. No relinking on future launches.
6. New middleware `auth.RequireAdapterToken` hashes the incoming bearer token, looks up `adapter_tokens`, rejects if missing/revoked, updates `last_used_at`, and injects the same player-context the session middleware already provides.

**Route auth widening:** the player-facing `/api` group currently only accepts a cookie session (`auth.RequireSession`). Phase 1 replaces that with a combined `auth.RequireSessionOrAdapterToken` middleware (session first, bearer token fallback) across the whole group, so the mod and the dashboard hit the *same* endpoints rather than a duplicated `/adapter/*` surface. This is a deliberate widening of Architecture's "adapters only talk to `/sessions/*` and `/games/:gameId/import-rules`" line — Phase 1 adds import and shop endpoints to what an adapter legitimately needs, so that line is now stale; noting the change here rather than leaving it silently inconsistent with Architecture.

`/api/adapter/link/start` and `/api/adapter/link/poll` stay unauthenticated (there's no token yet to check) — acceptable at this project's stated scale (small self-hosted instance, high-entropy short-TTL codes).

## Minecraft item catalog & tier calculation

**Carries to Phase 1.5:** none of this changes when the server becomes authoritative — the catalog and tier formula are vault-side and game-specific, not client-trust-specific.

`game_item_mappings` is seeded with the Phase 1 item set: tools (pickaxe/axe/shovel/hoe) and weapons (sword) × materials (wood/stone/iron/gold/diamond/netherite), armor × the same materials × 4 slots, plus a curated set of materials/building blocks (ores, ingots, common blocks). Tiers follow Minecraft's real tech-tier ladder for tools/weapons/armor (wood=1, stone=2, gold=3, iron=4, diamond=7, netherite=9 — gold intentionally sits below iron, matching Minecraft's own low-durability-but-fast-mining quirk rather than a naive rarity ordering) and a coarser rarity-based tier for materials/blocks. **This seed set is illustrative and admin-editable, not an exhaustive catalog** — same "numbers aren't final" posture as [Economy](https://github.com/nate-griff/MMO-CPG/wiki/Economy)'s shop prices.

**Tier formula**, computed vault-side at import time (never by the mod, per the "vault-side, data-driven" decision):

```
tier = min(10, baseTier + floor(sum(enchantmentLevels) / 2))
```

The mod reports raw enchantment data (`[{id, level}, ...]`) on import; the vault does the arithmetic. A Sharpness V + Unbreaking III sword (levels sum to 8) gets `+4` over its base tier; a single Sharpness I item gets `+0`. Base material tier still dominates — no amount of enchanting takes a wood tool above a bare diamond one.

**Enchantments are preserved verbatim, not reconstructed from tier.** Each enchantment is also written to the `CanonicalItem`'s `tags` field as `enchant:<id>:<level>` (e.g. `enchant:sharpness:5`). Tier is a derived/display number for rules and shop eligibility; claim-time reconstruction replays the tags directly rather than trying to invert the tier formula back into a specific enchantment combination (which is lossy and unnecessary when the exact data is one field away).

**Durability**: `stats.durability = currentDurability / maxDurability` (float, 0.0–1.0), using the catalog's `max_durability` for the item. Omitted entirely for non-damageable items (materials, blocks).

## Import endpoint

`POST /api/players/me/items/import`

```
Request:  { gameId: "minecraft", items: [
             { nativeItemId, quantity, currentDurability?, maxDurability?,
               enchantments?: [{ id, level }] }
           ] }
Response: { imported: CanonicalItem[], rejected: [{ nativeItemId, reason }] }
```

Per item: look up `game_item_mappings` (reject `"unsupported item"` if missing — the mod should already filter against a cached catalog copy, but the vault is authoritative, not the mod), compute tier and durability as above, check `economy.HasCapacity` (reject `"vault full"` if not — one distinct imported stack costs one slot, same rule Phase 0.5 already established), then insert a `Stored` `CanonicalItem` with `originGame='minecraft'`, `originItemId=nativeItemId`.

This isn't wrapped in a session — import is a direct mint, the reverse of checkout rather than a mirror of it. **The mod is responsible for removing the imported stack from the player's actual inventory immediately after a successful import call** — that's the client-trust boundary Decision #17 already accepts for Phase 1 (a purely client-embedded adapter can't be forced to do this honestly; Phase 1.5 is what closes that gap for real shared economies).

## Checkout / claim / heartbeat / reconcile

Real implementation of Architecture §4 against the existing `checkout_sessions` table:

1. **Eligibility.** Dashboard calls `POST /api/games/minecraft/eligibility`; vault evaluates the player's `Stored` items against the seeded `import_rules` rows, returns eligible/ineligible with reasons.
2. **Checkout.** Player selects items on the dashboard → `POST /api/sessions {gameId, itemIds}`. Vault creates the session, flips those items to `CheckedOut`.

   *Deviation from Architecture's original sketch:* no separate per-session token is issued. Architecture predates the adapter-token concept; now that the mod already authenticates every call with its own bearer token, a session is identified by `sessionId` alone — the vault checks the session's `player_id` against the authenticated caller on every session route, which is sufficient.
3. **Claim.** Mod calls `GET /api/players/me/sessions/active?gameId=minecraft` (new — lets the mod discover a session the *dashboard* created, without needing to know its ID) then `GET /api/sessions/:id`. For each `CheckedOut` item, the vault resolves the native item via the reverse lookup (`game_item_mappings` on `category`/`subcategory`/`material`), returning `{item, nativeItemId, durabilityFraction}`; the mod spawns the stack, sets damage from the durability fraction, and replays any `enchant:*` tags.
4. **Heartbeat.** Every 60s while the session is active in-world, mod calls `POST /api/sessions/:id/heartbeat` with current per-item state (durability, quantity). The vault updates both `checkout_sessions.last_heartbeat_at` and the live `CanonicalItem` rows in place — state is kept current continuously, not just captured at reconcile, so a crash loses at most one heartbeat interval of state.
5. **Reconcile.** On clean logout, `POST /api/sessions/:id/reconcile` with final state. Vault applies it, flips items back to `Stored` (or `Consumed` if quantity hits 0), session → `Reconciled`.
6. **Abandon timeout.** A periodic check (every 60s, in-process) flips any session with `last_heartbeat_at` older than 5 minutes and no `ended_at` to `Abandoned`, and its items to `Locked`. **Scope cut, stated explicitly:** no admin unlock tooling ships in Phase 1 — a `Locked` item in a solo/dev instance is fixed via direct DB access if it ever happens. The real manual-reconciliation UX is Decision #C, still Phase 5's job.

### Changes since the first build

The list above is the first design. These replace it where they differ:

- The mod calls `POST /api/sessions/:id/claim` before its first `/give`. One game client can claim a session, the claim counts as a heartbeat, and reconcile then needs the same `claimId`.
- A reconcile item may say `"unconfirmed": true`: it was sent into the game and never seen to arrive. The vault Locks it instead of returning or consuming it.
- A checkout that never heartbeated is returned to `Stored` after about an hour, not Locked.
- The admin site can return or discard Locked items.
- A row too big for an empty inventory is split: the claim reports the unsent `quantity`, which stays `Stored`.
- The mod previews an import (`POST /api/players/me/items/import/preview`) before removing anything, and leaves alone any stack carrying data the vault does not store (names, trims, contents and so on).

## Fabric mod: native UI

**Carries to Phase 1.5:** Phase 1.5's roadmap text explicitly says the modded client "gets the full first-class native vault UI... now talking to a live server rather than a local save." This is that UI — Phase 1.5 repoints its network calls at a live server instead of extending or replacing the screen itself.

A single `Screen` (Fabric's `Screen`/`ScreenHandler` APIs — not a fake chest inventory; there's no vanilla-client interop requirement to accommodate in Phase 1, so a real custom GUI is simpler and more flexible) opened by a configurable keybind and a `/vault` command as a fallback:

- **Not-linked state:** "Link this game to your vault" → triggers device-code start, displays the code and dashboard URL, polls in the background, transitions automatically once claimed.
- **MyVault tab:** list of owned `CanonicalItem`s (icon by category, tier badge, material, quantity), split `Stored`/`CheckedOut`.
- **Import tab:** live scan of the player's current inventory, filtered to catalog-recognized items, per-item selection (a checkbox per stack, plus select-all/none, and a "Send Selected (N)" button), "Send to Vault."
- **Checkout tab:** shows the active session (if the dashboard created one), "Claim" button.
- **Shop tab:** buy/sell allowlisted resources (below), with a per-row Vault/Inventory sell-source toggle (see Resource shop).
- **Link tab:** the linked-state view of the device-code flow above — link status, unlink/relink.

`VaultScreen` builds all five tabs (MyVault, Import, Checkout, Shop, Link) once the mod is linked; while unlinked it shows only the not-linked view (both states live in the same tab class).

**Coin balance is not a tab.** `WalletHud` (issue #82) is a persistent HUD element drawn in the bottom-right corner, polling the vault for the balance in the background independently of whichever tab or screen is open. It renders during ordinary play and is unaffected by `VaultScreen` (or any other screen) being open, since Minecraft draws the whole HUD layer before the active screen's background. `VaultScreen` additionally redraws that same balance at the same corner position from inside the screen itself — reading `WalletHud`'s already-fetched value rather than polling again — since the screen's own background would otherwise cover the HUD layer sitting underneath it there.

## Resource shop

Reuses Architecture's already-sketched player-facing endpoints, now implemented, available from **both** the dashboard and the mod's Shop tab (same endpoints — no in-game-only or dashboard-only path):

```
GET  /api/shop/:gameId          # listing (buy/sell prices)
POST /api/shop/:gameId/buy      # { subcategory, quantity }
POST /api/shop/:gameId/sell     # { subcategory, quantity }
```

Default `shop_listings` seed for Minecraft (illustrative, admin-tunable, buy always > sell per the existing CHECK constraint): coal, copper ingot, iron ingot, gold ingot, redstone, lapis lazuli, diamond, emerald, netherite scrap, cobblestone, oak log.

**Sell** has two paths, by design. The two-call path — import, then `POST /api/shop/:gameId/sell` against the resulting `Stored` `CanonicalItem` — is what the Shop tab's per-row "sell" action uses for a subcategory already in the vault: one player-facing click that is mechanically import-then-sell under the hood, keeping import as the only way an item ever becomes a `Stored` row.

A second, single-request path, `POST /api/shop/:gameId/sell-direct` (`SellDirect` in `shop.go`), sells straight out of the player's live inventory without ever creating a `CanonicalItem`: it resolves the native item id to a subcategory via the same `catalog.ForwardLookup` import uses, confirms that subcategory has a listing, and credits the wallet — no vault row is minted or touched. This is a deliberate, capacity-exempt convenience path, not a loophole: `importOne`'s `CountStoredItemsByOwner`/`HasCapacity` check exists specifically to gate items entering `Stored` state, and an item sold via `sell-direct` never enters that state in the first place, so there is no capacity slot for it to consume. It is still validated the same way any sale is — `ForwardLookup` and `GetShopListingBySubcategory` both have to succeed, so an unmapped or unlisted item is still rejected — it just skips the capacity check that only applies to items actually being stored. The mod's bulk "Sell inventory" button and the Shop tab's per-row Inventory-mode sell (see Fabric mod: native UI) both use this path; the row's Vault-mode sell uses the two-call path above.

**Buy** mints a `Stored` `CanonicalItem` like any other — no special-cased instant-spawn-in-game path. A bought item is retrieved the same way any vault item is: through the normal checkout/claim flow. (Phase 1's "done when" criterion only requires selling to work end-to-end; buy reusing the existing claim path rather than adding a second delivery mechanism is a deliberate simplification, not a gap.)

## Admin Backend additions

Both follow the existing `admin.go` GET/PUT-whole-table pattern:

```
GET  /admin/game-item-mappings/:gameId   # current catalog rows for a game
PUT  /admin/game-item-mappings/:gameId   # replace them
GET  /admin/shop/:gameId                 # current ShopListing rows
PUT  /admin/shop/:gameId                 # replace them
```

`import_rules` stays migration-seeded only in Phase 1 (see Scope) — no admin endpoint for it yet.

The admin router these routes hang off runs on its own port, `ADMIN_PORT` (`vault/internal/config/config.go`), defaulting to `8081` when unset — separate from the player-facing `PORT` (default `8080`) so the two surfaces can be exposed differently. `docker-compose.yml` publishes it as `127.0.0.1:8081:8081`, bound to localhost only, unlike the player port's plain `8080:8080` — the admin surface is reachable from the host machine but not the wider network the container's host sits on.

## Dashboard

- **Items view** (`dashboard/src/App.tsx`, currently a placeholder list): real categorized display — icon by `category`, tier badge, material, quantity, `Stored`/`CheckedOut` state.
- **`/link` page:** code-entry form calling `POST /api/players/me/link-device`.
- **`/checkout` page:** game picker (Minecraft only for now) → eligibility-evaluated item list → multi-select → create session.
- **`/shop` page:** listing with buy/sell controls, wallet balance shown alongside (reusing Phase 0.5's wallet display pattern).
- `dashboard/src/api.ts`: typed functions for all new endpoints, following the existing `fetch(..., { credentials: "include" })` pattern.

## Local dev & testing

**Vault (Go) side** — fully automatable, same as Phase 0/0.5: unit tests for the tier formula, catalog lookups (forward and reverse), capacity checks, and shop pricing live alongside the existing `*_test.go` files and run via `go test ./...`. A small script (curl or a Go test harness) simulating the mod's HTTP calls (link → import → checkout → claim → heartbeat → reconcile → shop buy/sell) exercises the full contract without a real Minecraft client, and should ship as part of this phase so the API surface has *some* automated coverage even though the mod itself doesn't.

**Mod (Fabric/Java) side** — cannot be automatically verified here: rendering a `Screen`, scanning a live inventory, and spawning/despawning items all require an actual running Minecraft client, which isn't available in this environment. The implementation plan should carry an explicit manual-test checklist for mod-side work (link flow, import, claim into a fresh world, shop buy/sell, enchantment round-trip) instead of claiming automated coverage it can't have.

Local setup needed before implementation starts (see chat for the concrete walkthrough): a JDK matching the target Minecraft version's Fabric Loader requirement, the Fabric example mod template (Loom Gradle plugin) as scaffolding, a Discord application configured for OAuth (reusing Phase 0's setup, pointed at a local vault instance), and the vault service running locally (`go run` or `docker-compose up`) for the mod to talk to.

## CI

No workflow changes to the existing Go/dashboard jobs — `go build/vet/test ./...` and the dashboard's `npm test`/`npm run build` continue to cover the new endpoints, migration, and dashboard pages. The Fabric mod is a new Gradle project; CI should gain a `./gradlew build` job for it (compiles + runs any mod-side unit tests that don't require a live client — Fabric supports these via its game-test framework, but writing them is not required for Phase 1 given the manual-test posture above) so a broken mod build still fails CI even though full functional coverage doesn't exist.

## Issue mapping

- **[#11](https://github.com/nate-griff/MMO-CPG/issues/11)** (Minecraft resource shop) — resolved by this spec's Resource Shop section.
- No other Phase 1 work had pre-existing tracked design-decision issues (unlike Phase 0.5's three). This spec is the first pass at all of it — account linking, mapping-data location, mod UI shape, tier formula, and the checkout/claim implementation — resolved directly here rather than split into further tracker issues, consistent with how Phase 0.5's spec was executed task-by-task rather than one-issue-per-task.

**Done when** (per Roadmap): you can hold a diamond sword in Minecraft, have it appear correctly categorized in the web dashboard, pull it back into a fresh Minecraft world, and sell a stack of an allowlisted ore for coins.
