# Phase 1 — Minecraft Vault Round-Trip Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build the Phase 1 round-trip end-to-end — device-code adapter auth, a Minecraft item catalog, import/checkout/heartbeat/reconcile, the resource shop, a real dashboard, and a Fabric mod with a native vault UI.

**Architecture:** Extends the existing Go vault service (chi router, sqlc/SQLite, scs sessions) with a new migration, new handler files following the established package-per-concern layout, and a combined session-or-bearer-token auth middleware. Extends the React dashboard with view components (no router — matches the existing single-page pattern). Adds a new Fabric mod project under `adapters/minecraft/` that talks to the vault exclusively over the new adapter-token-authenticated `/api` surface.

**Tech Stack:** Go 1.25 / chi v5 / sqlc v1.27 / goose / SQLite (vault, unchanged from Phase 0/0.5). React 19 / TypeScript / Vite / Vitest (dashboard, unchanged). Java (Fabric mod, new) targeting Minecraft **26.2**. Correction from this plan's first draft: 26.2 has no Yarn mappings published, which looked like a blocker — but per project-owner correction, Mojang changed this starting with **26.1**: the game now ships as unobfuscated Java (real class/method/field names baked into the jar itself), which is exactly what Yarn used to exist to provide. Yarn mappings are therefore not just unavailable but **unnecessary** from 26.1 onward — Loom builds directly against the vanilla jar's own native names, no separate mapping/deobfuscation step at all. This is a significant, recent toolchain change with no prior-version precedent I have training knowledge of; Task 14 carries a strong "verify before implementing" step for the exact Loom configuration this requires. Confirmed live on 2026-08-03: Fabric Loader **0.19.3**, Fabric API **0.156.0+26.2**.

## Global Constraints

- Go module path: `github.com/nate-griff/MMO-CPG/vault`. New Go code lives under `vault/internal/...`, following the existing one-package-per-concern layout (`api`, `auth`, `economy`, `models`, `db`).
- All new SQL goes through sqlc: hand-write queries in `vault/db/queries.sql`, then run `sqlc generate` from `vault/` to regenerate `vault/internal/db/{db.go,models.go,queries.sql.go}` — never hand-edit those three generated files.
- Every DB write that touches more than one table (wallet debit + ledger row + capacity bump, item mint + capacity check, etc.) runs inside one `h.DB.BeginTx` / `txQueries := h.Queries.WithTx(tx)` / `defer tx.Rollback()` / `tx.Commit()` block, matching `vault/internal/api/wallet.go`'s `PurchaseSlots`.
- Every new handler reads the player ID via `h.Sessions.GetString(r.Context(), auth.SessionKeyPlayerID)` for session-authenticated routes, or the injected adapter-token player-ID context for adapter routes (Task 3) — never trust a player ID from the request body.
- JSON responses always go through the existing `writeJSON` helper in `vault/internal/api/players.go`. Errors always go through `http.Error(w, "<message>", <status>)`, lowercase message, matching every existing handler.
- Dashboard: no new npm dependencies (no router library) — new views are plain components switched by local `useState`, matching `dashboard/src/App.tsx`'s existing single-page style. All new `dashboard/src/api.ts` functions use `fetch(..., { credentials: "include" })` and throw on `!res.ok`, matching the existing functions.
- **Fabric mod, Minecraft-API-touching code only** (inventory scanning, screens, keybinds — NOT the HTTP client or link/token logic, which are plain Java): 26.2 is a full version line beyond the newest Minecraft release in my training data (my confident knowledge tops out around the 1.21.x, post-1.20.5 data-components era — `DataComponentTypes`, `ItemStack`, `Screen`/`DrawContext`). This plan's code for those tasks is my best-effort draft from that last-known API shape, not a verified match for 26.2 specifically — treat it as materially less certain than a same-line patch bump would be, since 26.x may have restructured things I have no visibility into (the unobfuscation change itself is one example of a 26.x change I only know about because you told me). Every Minecraft-API-touching task carries a **"Verify before implementing"** step — with real native names now baked into the jar (no Yarn translation layer), IntelliJ's "Go to Declaration"/"Go to Source" on any Minecraft class will show you the actual current method signatures directly, which makes this verification step faster and more reliable than it would have been under the old Yarn-mapped toolchain. Do this check before trusting any Minecraft-API-touching code below.
- Testing split (per the spec's Local Dev & Testing section): Go-side tasks are TDD with real `go test` runs at each step. Fabric-mod tasks end each task's steps with a **manual test checkpoint** — a pause for you to run `./gradlew runClient` and confirm specific in-game behavior — instead of an automated test run.
- Commit after every task, following this repo's existing commit style (no `--no-verify`, message describes the "why").

---

## File structure

```
vault/
  internal/migrations/sql/00003_phase1_minecraft.sql   # new (Task 1)
  db/queries.sql                                        # extended (Tasks 1, 6, 8-9, 11-12)
  internal/db/{db.go,models.go,queries.sql.go}           # regenerated, not hand-edited
  internal/economy/tier.go (+_test.go)                    # new (Task 2)
  internal/auth/adaptertoken.go (+_test.go)               # new (Task 3)
  internal/api/adapterlink.go (+_test.go)                 # new (Task 4)
  internal/catalog/catalog.go (+_test.go)                 # new (Task 5)
  internal/api/admincatalog.go (+_test.go)                 # new (Task 6)
  internal/api/itemsimport.go (+_test.go)                   # new (Task 7)
  internal/api/sessions.go (+_test.go)                        # new (Tasks 8-9)
  internal/reconcile/abandon.go (+_test.go)                    # new (Task 10)
  internal/api/shop.go (+_test.go)                              # new (Task 11)
  internal/api/adminshop.go (+_test.go)                          # new (Task 12)
  internal/api/router.go                                         # modified (Tasks 3-4, 7-8, 11)
  cmd/vault/main.go                                               # modified (Task 10)
  internal/api/phase1contract_test.go                             # new (Task 13)
adapters/minecraft/                                                # new Gradle project (Task 14)
  build.gradle, settings.gradle, gradle.properties
  src/main/resources/fabric.mod.json
  src/main/java/dev/nategriff/mmocpg/
    MmoCpgMod.java                (Task 14)
    VaultApiClient.java (+ test)  (Task 15)
    LinkManager.java (+ test)     (Task 16)
    InventoryScanner.java         (Task 17)
    VaultScreen.java + LinkTab/WalletTab (Task 18)
    MyVaultTab.java, ImportTab.java (Task 19)
    CheckoutTab.java, ShopTab.java (Task 20)
    ModKeybindings.java, VaultCommand.java (Task 21)
dashboard/src/
  views/ItemsView.tsx (+.test.tsx)                            # new (Task 22, extracted from App.tsx)
  views/LinkView.tsx (+.test.tsx)                              # new (Task 23)
  views/CheckoutView.tsx (+.test.tsx)                          # new (Task 24)
  views/ShopView.tsx (+.test.tsx)                               # new (Task 25)
  api.ts                                                         # extended (Tasks 22-25)
  App.tsx                                                        # modified (Tasks 22-25)
.github/workflows/ci.yml                                          # modified (Task 26)
```

---

## Task 1: Migration 00003 + Minecraft catalog/shop seed data

**Files:**
- Create: `vault/internal/migrations/sql/00003_phase1_minecraft.sql`
- Modify: `vault/db/queries.sql` (append)
- Test: `vault/internal/migrations/migrations_test.go` (existing file — add one test)

**Interfaces:**
- Produces: tables `adapter_tokens`, `device_links`, `game_item_mappings`, `shop_listings`; seeded `import_rules` rows for `minecraft`; sqlc queries `CreateAdapterToken`, `GetAdapterTokenByHash`, `TouchAdapterToken`, `CreateDeviceLink`, `GetDeviceLinkByCode`, `ConfirmDeviceLink`, `ClaimDeviceLink`, `ListGameItemMappings`, `GetGameItemMappingByNativeID`, `GetGameItemMappingByReverseKey`, `ReplaceGameItemMappings` (delete+bulk-insert pattern, see Task 7), `ListShopListings`, `GetShopListingBySubcategory`, `ReplaceShopListings`.

- [ ] **Step 1: Check the existing migrations test file's pattern**

Read `vault/internal/migrations/migrations_test.go` first — it already has a test that runs `migrations.Run` against a temp SQLite file and checks table existence. Follow its exact style for the new test below.

- [ ] **Step 2: Write the migration**

```sql
-- +goose Up
CREATE TABLE adapter_tokens (
    token_hash TEXT PRIMARY KEY,
    player_id TEXT NOT NULL REFERENCES players(id),
    label TEXT NOT NULL DEFAULT '',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_used_at TIMESTAMP,
    revoked_at TIMESTAMP
);
CREATE INDEX adapter_tokens_player_idx ON adapter_tokens(player_id);

CREATE TABLE device_links (
    code TEXT PRIMARY KEY,
    player_id TEXT REFERENCES players(id),
    status TEXT NOT NULL DEFAULT 'Pending',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMP NOT NULL
);

CREATE TABLE game_item_mappings (
    id TEXT PRIMARY KEY,
    game_id TEXT NOT NULL,
    native_item_id TEXT NOT NULL,
    category TEXT NOT NULL,
    subcategory TEXT NOT NULL,
    base_tier INTEGER NOT NULL,
    material TEXT,
    element TEXT,
    max_durability INTEGER,
    UNIQUE(game_id, native_item_id)
);
CREATE UNIQUE INDEX game_item_mappings_reverse_idx
    ON game_item_mappings(game_id, category, subcategory, COALESCE(material, ''));

CREATE TABLE shop_listings (
    id TEXT PRIMARY KEY,
    game_id TEXT NOT NULL,
    category TEXT NOT NULL,
    subcategory TEXT NOT NULL,
    sell_price INTEGER NOT NULL,
    buy_price INTEGER NOT NULL CHECK (buy_price > sell_price),
    UNIQUE(game_id, subcategory)
);

INSERT INTO import_rules (id, game_id, category, allowed, max_tier) VALUES
    (lower(hex(randomblob(16))), 'minecraft', 'Weapon', 1, 10),
    (lower(hex(randomblob(16))), 'minecraft', 'Tool', 1, 10),
    (lower(hex(randomblob(16))), 'minecraft', 'Armor', 1, 10),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 1, 10),
    (lower(hex(randomblob(16))), 'minecraft', 'BuildingBlock', 1, 10);

-- Tools + weapons: base_tier follows Minecraft's real tech ladder (gold
-- intentionally below iron — low durability/high speed, not a naive rarity
-- ordering). max_durability values are vanilla Java Edition constants.
INSERT INTO game_item_mappings (id, game_id, native_item_id, category, subcategory, base_tier, material, max_durability) VALUES
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:wooden_sword', 'Weapon', 'Sword', 1, 'Wood', 59),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:stone_sword', 'Weapon', 'Sword', 2, 'Stone', 131),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:golden_sword', 'Weapon', 'Sword', 3, 'Gold', 32),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:iron_sword', 'Weapon', 'Sword', 4, 'Iron', 250),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:diamond_sword', 'Weapon', 'Sword', 7, 'Diamond', 1561),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:netherite_sword', 'Weapon', 'Sword', 9, 'Netherite', 2031),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:wooden_pickaxe', 'Tool', 'Pickaxe', 1, 'Wood', 59),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:stone_pickaxe', 'Tool', 'Pickaxe', 2, 'Stone', 131),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:golden_pickaxe', 'Tool', 'Pickaxe', 3, 'Gold', 32),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:iron_pickaxe', 'Tool', 'Pickaxe', 4, 'Iron', 250),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:diamond_pickaxe', 'Tool', 'Pickaxe', 7, 'Diamond', 1561),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:netherite_pickaxe', 'Tool', 'Pickaxe', 9, 'Netherite', 2031),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:wooden_axe', 'Tool', 'Axe', 1, 'Wood', 59),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:stone_axe', 'Tool', 'Axe', 2, 'Stone', 131),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:golden_axe', 'Tool', 'Axe', 3, 'Gold', 32),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:iron_axe', 'Tool', 'Axe', 4, 'Iron', 250),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:diamond_axe', 'Tool', 'Axe', 7, 'Diamond', 1561),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:netherite_axe', 'Tool', 'Axe', 9, 'Netherite', 2031),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:wooden_shovel', 'Tool', 'Shovel', 1, 'Wood', 59),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:stone_shovel', 'Tool', 'Shovel', 2, 'Stone', 131),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:golden_shovel', 'Tool', 'Shovel', 3, 'Gold', 32),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:iron_shovel', 'Tool', 'Shovel', 4, 'Iron', 250),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:diamond_shovel', 'Tool', 'Shovel', 7, 'Diamond', 1561),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:netherite_shovel', 'Tool', 'Shovel', 9, 'Netherite', 2031),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:wooden_hoe', 'Tool', 'Hoe', 1, 'Wood', 59),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:stone_hoe', 'Tool', 'Hoe', 2, 'Stone', 131),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:golden_hoe', 'Tool', 'Hoe', 3, 'Gold', 32),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:iron_hoe', 'Tool', 'Hoe', 4, 'Iron', 250),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:diamond_hoe', 'Tool', 'Hoe', 7, 'Diamond', 1561),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:netherite_hoe', 'Tool', 'Hoe', 9, 'Netherite', 2031);

-- Armor: same ladder, 4 slots.
INSERT INTO game_item_mappings (id, game_id, native_item_id, category, subcategory, base_tier, material, max_durability)
SELECT lower(hex(randomblob(16))), 'minecraft', native_item_id, 'Armor', subcategory, base_tier, material, max_durability
FROM (VALUES
    ('minecraft:leather_helmet', 'Helmet', 1, 'Leather', 55),
    ('minecraft:leather_chestplate', 'Chestplate', 1, 'Leather', 80),
    ('minecraft:leather_leggings', 'Leggings', 1, 'Leather', 75),
    ('minecraft:leather_boots', 'Boots', 1, 'Leather', 65),
    ('minecraft:golden_helmet', 'Helmet', 3, 'Gold', 77),
    ('minecraft:golden_chestplate', 'Chestplate', 3, 'Gold', 112),
    ('minecraft:golden_leggings', 'Leggings', 3, 'Gold', 105),
    ('minecraft:golden_boots', 'Boots', 3, 'Gold', 91),
    ('minecraft:iron_helmet', 'Helmet', 4, 'Iron', 165),
    ('minecraft:iron_chestplate', 'Chestplate', 4, 'Iron', 240),
    ('minecraft:iron_leggings', 'Leggings', 4, 'Iron', 225),
    ('minecraft:iron_boots', 'Boots', 4, 'Iron', 195),
    ('minecraft:diamond_helmet', 'Helmet', 7, 'Diamond', 363),
    ('minecraft:diamond_chestplate', 'Chestplate', 7, 'Diamond', 528),
    ('minecraft:diamond_leggings', 'Leggings', 7, 'Diamond', 495),
    ('minecraft:diamond_boots', 'Boots', 7, 'Diamond', 429),
    ('minecraft:netherite_helmet', 'Helmet', 9, 'Netherite', 407),
    ('minecraft:netherite_chestplate', 'Chestplate', 9, 'Netherite', 592),
    ('minecraft:netherite_leggings', 'Leggings', 9, 'Netherite', 555),
    ('minecraft:netherite_boots', 'Boots', 9, 'Netherite', 481)
) AS v(native_item_id, subcategory, base_tier, material, max_durability);

-- Materials / building blocks: no durability, coarser rarity-based tier.
-- subcategory doubles as the shop's item key (see shop_listings below).
INSERT INTO game_item_mappings (id, game_id, native_item_id, category, subcategory, base_tier) VALUES
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:cobblestone', 'BuildingBlock', 'Cobblestone', 1),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:oak_log', 'Material', 'OakLog', 1),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:coal', 'Material', 'Coal', 2),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:copper_ingot', 'Material', 'CopperIngot', 2),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:redstone', 'Material', 'Redstone', 3),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:lapis_lazuli', 'Material', 'LapisLazuli', 3),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:iron_ingot', 'Material', 'IronIngot', 3),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:gold_ingot', 'Material', 'GoldIngot', 3),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:emerald', 'Material', 'Emerald', 5),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:diamond', 'Material', 'Diamond', 6),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:netherite_scrap', 'Material', 'NetheriteScrap', 8);

-- Resource shop defaults (illustrative, admin-tunable — see Decisions/Economy).
INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price) VALUES
    (lower(hex(randomblob(16))), 'minecraft', 'BuildingBlock', 'Cobblestone', 1, 3),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'OakLog', 2, 5),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'Coal', 3, 7),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'CopperIngot', 4, 9),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'Redstone', 4, 9),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'LapisLazuli', 5, 11),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'IronIngot', 6, 13),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'GoldIngot', 8, 17),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'Emerald', 15, 30),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'Diamond', 25, 50),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'NetheriteScrap', 60, 110);

-- +goose Down
DROP TABLE shop_listings;
DROP TABLE game_item_mappings;
DROP TABLE device_links;
DROP TABLE adapter_tokens;
DELETE FROM import_rules WHERE game_id = 'minecraft';
```

- [ ] **Step 3: Append the sqlc query definitions**

Add to `vault/db/queries.sql`:

```sql
-- name: CreateAdapterToken :one
INSERT INTO adapter_tokens (token_hash, player_id, label) VALUES (?, ?, ?) RETURNING *;

-- name: GetAdapterTokenByHash :one
SELECT * FROM adapter_tokens WHERE token_hash = ? AND revoked_at IS NULL;

-- name: TouchAdapterToken :exec
UPDATE adapter_tokens SET last_used_at = CURRENT_TIMESTAMP WHERE token_hash = ?;

-- name: CreateDeviceLink :one
INSERT INTO device_links (code, expires_at) VALUES (?, ?) RETURNING *;

-- name: GetDeviceLinkByCode :one
SELECT * FROM device_links WHERE code = ?;

-- name: ConfirmDeviceLink :one
UPDATE device_links SET player_id = sqlc.arg(player_id), status = 'Confirmed'
WHERE code = sqlc.arg(code) AND status = 'Pending' AND expires_at > CURRENT_TIMESTAMP
RETURNING *;

-- name: ClaimDeviceLink :one
UPDATE device_links SET status = 'Claimed'
WHERE code = sqlc.arg(code) AND status = 'Confirmed'
RETURNING *;

-- name: ListGameItemMappings :many
SELECT * FROM game_item_mappings WHERE game_id = ? ORDER BY native_item_id;

-- name: GetGameItemMappingByNativeID :one
SELECT * FROM game_item_mappings WHERE game_id = ? AND native_item_id = ?;

-- name: GetGameItemMappingByReverseKey :one
SELECT * FROM game_item_mappings
WHERE game_id = ? AND category = ? AND subcategory = ? AND COALESCE(material, '') = COALESCE(?, '');

-- name: DeleteGameItemMappings :exec
DELETE FROM game_item_mappings WHERE game_id = ?;

-- name: CreateGameItemMapping :one
INSERT INTO game_item_mappings (id, game_id, native_item_id, category, subcategory, base_tier, material, element, max_durability)
VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING *;

-- name: ListShopListings :many
SELECT * FROM shop_listings WHERE game_id = ? ORDER BY subcategory;

-- name: GetShopListingBySubcategory :one
SELECT * FROM shop_listings WHERE game_id = ? AND subcategory = ?;

-- name: DeleteShopListings :exec
DELETE FROM shop_listings WHERE game_id = ?;

-- name: CreateShopListing :one
INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price)
VALUES (?, ?, ?, ?, ?, ?) RETURNING *;
```

- [ ] **Step 4: Regenerate sqlc code**

Run: `cd vault && sqlc generate`
Expected: `internal/db/{db.go,models.go,queries.sql.go}` change; no manual edits needed.

- [ ] **Step 5: Write the migration test**

Add to `vault/internal/migrations/migrations_test.go` (follow the file's existing test-per-table pattern exactly):

```go
func TestMigrationsCreatePhase1Tables(t *testing.T) {
	sqlDB := newTestDB(t) // reuse this file's existing helper
	if err := Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}
	for _, table := range []string{"adapter_tokens", "device_links", "game_item_mappings", "shop_listings"} {
		var name string
		err := sqlDB.QueryRow(`SELECT name FROM sqlite_master WHERE type='table' AND name=?`, table).Scan(&name)
		if err != nil {
			t.Errorf("table %q not created: %v", table, err)
		}
	}
	var ruleCount int
	if err := sqlDB.QueryRow(`SELECT COUNT(*) FROM import_rules WHERE game_id = 'minecraft'`).Scan(&ruleCount); err != nil {
		t.Fatalf("counting minecraft import_rules: %v", err)
	}
	if ruleCount != 5 {
		t.Errorf("expected 5 seeded minecraft import_rules, got %d", ruleCount)
	}
}
```

(If `migrations_test.go` has no reusable `newTestDB` helper, open `sql.Open("sqlite", filepath.Join(t.TempDir(), "test.db"))` directly, matching `router_test.go`'s `newTestRouter`.)

- [ ] **Step 6: Run the test**

Run: `cd vault && go test ./internal/migrations/... -run TestMigrationsCreatePhase1Tables -v`
Expected: PASS

- [ ] **Step 7: Commit**

```bash
git add vault/internal/migrations/sql/00003_phase1_minecraft.sql vault/db/queries.sql vault/internal/db vault/internal/migrations/migrations_test.go
git commit -m "feat(vault): add Phase 1 schema — adapter tokens, device links, item catalog, shop"
```

**Suggested model:** standard (schema correctness + the NULL-safe unique index matter).
**Human checkpoint:** none.

---

## Task 2: Tier calculation

**Files:**
- Create: `vault/internal/economy/tier.go`
- Test: `vault/internal/economy/tier_test.go`

**Interfaces:**
- Produces: `func ComputeTier(baseTier int64, enchantLevels []int64) int64` — used by Task 8's import handler.

- [ ] **Step 1: Write the failing tests**

```go
package economy

import "testing"

func TestComputeTierNoEnchantmentsReturnsBaseTier(t *testing.T) {
	if got := ComputeTier(4, nil); got != 4 {
		t.Errorf("ComputeTier(4, nil) = %d, want 4", got)
	}
}

func TestComputeTierSumsEnchantLevelsAtHalfWeight(t *testing.T) {
	// Sharpness V + Unbreaking III: levels sum to 8, floor(8/2) = 4.
	if got := ComputeTier(7, []int64{5, 3}); got != 11 {
		t.Errorf("ComputeTier(7, [5,3]) = %d, want 11 before capping", got)
	}
}

func TestComputeTierCapsAtTen(t *testing.T) {
	if got := ComputeTier(9, []int64{5, 5, 5}); got != 10 {
		t.Errorf("ComputeTier(9, [5,5,5]) = %d, want 10 (capped)", got)
	}
}

func TestComputeTierOddSumFloorsDown(t *testing.T) {
	// A single Sharpness I: floor(1/2) = 0, no bump.
	if got := ComputeTier(1, []int64{1}); got != 1 {
		t.Errorf("ComputeTier(1, [1]) = %d, want 1", got)
	}
}
```

- [ ] **Step 2: Run to verify failure**

Run: `cd vault && go test ./internal/economy/... -run TestComputeTier -v`
Expected: FAIL (`ComputeTier` undefined)

- [ ] **Step 3: Implement**

```go
package economy

// ComputeTier applies the Phase 1 enchantment-tier formula:
// tier = min(10, baseTier + floor(sum(enchantLevels) / 2)). Base material
// tier dominates — enchantments can never lift a low-tier item above a
// bare high-tier one, only push it up within reach of the cap.
func ComputeTier(baseTier int64, enchantLevels []int64) int64 {
	var sum int64
	for _, lvl := range enchantLevels {
		sum += lvl
	}
	tier := baseTier + sum/2
	if tier > 10 {
		return 10
	}
	return tier
}
```

- [ ] **Step 4: Run to verify pass**

Run: `cd vault && go test ./internal/economy/... -run TestComputeTier -v`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add vault/internal/economy/tier.go vault/internal/economy/tier_test.go
git commit -m "feat(vault): add enchantment-aware tier calculation"
```

**Suggested model:** cheap/haiku (pure function, complete spec, one file).
**Human checkpoint:** none.

---

## Task 3: Adapter bearer-token auth

**Files:**
- Create: `vault/internal/auth/adaptertoken.go`
- Test: `vault/internal/auth/adaptertoken_test.go`
- Modify: `vault/internal/api/router.go`

**Interfaces:**
- Consumes: `db.Queries.CreateAdapterToken`, `GetAdapterTokenByHash`, `TouchAdapterToken` (Task 1). `auth.SessionKeyPlayerID` (existing).
- Produces: `func GenerateAdapterToken() (raw string, hash string, err error)`, `func HashAdapterToken(raw string) string`, `func RequireAdapterTokenOrSession(sessions *scs.SessionManager, queries *db.Queries) func(http.Handler) http.Handler` — sets the same `auth.SessionKeyPlayerID` context value on success (via `sessions.Put`, since Task 4+ handlers all read the player ID the existing way) so every downstream handler is agnostic to which auth path was used.

- [ ] **Step 1: Write the failing tests**

```go
package auth

import (
	"database/sql"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"

	"github.com/alexedwards/scs/v2"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

func newAdapterTestQueries(t *testing.T) *db.Queries {
	t.Helper()
	path := filepath.Join(t.TempDir(), "test.db")
	sqlDB, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	t.Cleanup(func() { sqlDB.Close() })
	if err := migrations.Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}
	return db.New(sqlDB)
}

func TestGenerateAdapterTokenHashIsDeterministic(t *testing.T) {
	raw, hash, err := GenerateAdapterToken()
	if err != nil {
		t.Fatalf("GenerateAdapterToken: %v", err)
	}
	if raw == "" || hash == "" || raw == hash {
		t.Fatalf("expected distinct non-empty raw/hash, got %q / %q", raw, hash)
	}
	if HashAdapterToken(raw) != hash {
		t.Fatal("HashAdapterToken(raw) must reproduce the same hash GenerateAdapterToken returned")
	}
}

func TestRequireAdapterTokenOrSessionRejectsMissingAuth(t *testing.T) {
	queries := newAdapterTestQueries(t)
	sessions := scs.New()
	middleware := RequireAdapterTokenOrSession(sessions, queries)

	mux := http.NewServeMux()
	mux.Handle("/api/test", middleware(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
	})))
	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	defer srv.Close()

	resp, err := http.Get(srv.URL + "/api/test")
	if err != nil {
		t.Fatalf("GET: %v", err)
	}
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401, got %d", resp.StatusCode)
	}
}

func TestRequireAdapterTokenOrSessionAcceptsValidBearerToken(t *testing.T) {
	queries := newAdapterTestQueries(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	raw, hash, err := GenerateAdapterToken()
	if err != nil {
		t.Fatalf("GenerateAdapterToken: %v", err)
	}
	if _, err := queries.CreateAdapterToken(t.Context(), db.CreateAdapterTokenParams{TokenHash: hash, PlayerID: player.ID, Label: "test"}); err != nil {
		t.Fatalf("CreateAdapterToken: %v", err)
	}

	sessions := scs.New()
	middleware := RequireAdapterTokenOrSession(sessions, queries)
	var seenPlayerID string
	mux := http.NewServeMux()
	mux.Handle("/api/test", middleware(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seenPlayerID = sessions.GetString(r.Context(), SessionKeyPlayerID)
		w.WriteHeader(http.StatusOK)
	})))
	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	defer srv.Close()

	req, _ := http.NewRequest(http.MethodGet, srv.URL+"/api/test", nil)
	req.Header.Set("Authorization", "Bearer "+raw)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("GET: %v", err)
	}
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200, got %d", resp.StatusCode)
	}
	if seenPlayerID != player.ID {
		t.Errorf("expected downstream handler to see player ID %q, got %q", player.ID, seenPlayerID)
	}
}

func TestRequireAdapterTokenOrSessionRejectsUnknownToken(t *testing.T) {
	queries := newAdapterTestQueries(t)
	sessions := scs.New()
	middleware := RequireAdapterTokenOrSession(sessions, queries)
	mux := http.NewServeMux()
	mux.Handle("/api/test", middleware(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
	})))
	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	defer srv.Close()

	req, _ := http.NewRequest(http.MethodGet, srv.URL+"/api/test", nil)
	req.Header.Set("Authorization", "Bearer not-a-real-token")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("GET: %v", err)
	}
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401, got %d", resp.StatusCode)
	}
}
```

- [ ] **Step 2: Run to verify failure**

Run: `cd vault && go test ./internal/auth/... -run TestRequireAdapterTokenOrSession -v`
Expected: FAIL (undefined symbols)

- [ ] **Step 3: Implement**

```go
package auth

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"net/http"
	"strings"

	"github.com/alexedwards/scs/v2"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// GenerateAdapterToken returns a new 256-bit random token in both its raw
// form (sent to the client once, never stored) and its SHA-256 hash (what
// actually gets persisted to adapter_tokens.token_hash).
func GenerateAdapterToken() (raw string, hash string, err error) {
	buf := make([]byte, 32)
	if _, err := rand.Read(buf); err != nil {
		return "", "", err
	}
	raw = hex.EncodeToString(buf)
	return raw, HashAdapterToken(raw), nil
}

func HashAdapterToken(raw string) string {
	sum := sha256.Sum256([]byte(raw))
	return hex.EncodeToString(sum[:])
}

// RequireAdapterTokenOrSession accepts either an existing cookie session
// (dashboard) or an `Authorization: Bearer <token>` adapter token (mod),
// so both callers can share the same /api routes. On a valid bearer token
// it writes the resolved player ID into the session under the same
// SessionKeyPlayerID a cookie session would use, so every downstream
// handler stays agnostic to which auth path succeeded.
func RequireAdapterTokenOrSession(sessions *scs.SessionManager, queries *db.Queries) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if sessions.GetString(r.Context(), SessionKeyPlayerID) != "" {
				next.ServeHTTP(w, r)
				return
			}

			authHeader := r.Header.Get("Authorization")
			raw, ok := strings.CutPrefix(authHeader, "Bearer ")
			if !ok || raw == "" {
				http.Error(w, "unauthorized", http.StatusUnauthorized)
				return
			}

			token, err := queries.GetAdapterTokenByHash(r.Context(), HashAdapterToken(raw))
			if err != nil {
				http.Error(w, "unauthorized", http.StatusUnauthorized)
				return
			}

			_ = queries.TouchAdapterToken(r.Context(), token.TokenHash)
			sessions.Put(r.Context(), SessionKeyPlayerID, token.PlayerID)
			next.ServeHTTP(w, r)
		})
	}
}
```

- [ ] **Step 4: Run to verify pass**

Run: `cd vault && go test ./internal/auth/... -v`
Expected: PASS (all `auth` package tests, including pre-existing ones)

- [ ] **Step 5: Wire into the router**

Modify `vault/internal/api/router.go`: replace `r.Use(auth.RequireSession(deps.Sessions))` inside the `/api` route group with `r.Use(auth.RequireAdapterTokenOrSession(deps.Sessions, deps.Queries))`. Leave `auth.RequireSession` itself untouched (still used nowhere else yet, but keep the symbol — Task 4's link-confirm route still needs pure cookie-session auth, since a device link is confirmed from the browser, not the mod).

- [ ] **Step 6: Update `router_test.go`'s existing `TestApiMeRequiresSession`**

That test's name and 401 assertion still hold (no bearer token = still 401), so it needs no code change — just re-run the full suite to confirm nothing broke:

Run: `cd vault && go test ./... -v`
Expected: PASS (all packages)

- [ ] **Step 7: Commit**

```bash
git add vault/internal/auth/adaptertoken.go vault/internal/auth/adaptertoken_test.go vault/internal/api/router.go
git commit -m "feat(vault): add adapter bearer-token auth alongside cookie sessions"
```

**Suggested model:** standard (security-sensitive; touches shared middleware).
**Human checkpoint:** none.

---

## Task 4: Device-code linking endpoints

**Files:**
- Create: `vault/internal/api/adapterlink.go`
- Test: `vault/internal/api/adapterlink_test.go`
- Modify: `vault/internal/api/router.go`

**Interfaces:**
- Consumes: `auth.GenerateAdapterToken`, `db.Queries.{CreateDeviceLink,GetDeviceLinkByCode,ConfirmDeviceLink,ClaimDeviceLink,CreateAdapterToken}` (Tasks 1, 3).
- Produces: `AdapterLinkHandler` with `Start`, `Poll` (unauthenticated), `Confirm` (session-authenticated) — routes below.

- [ ] **Step 1: Write the failing tests**

```go
package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

func TestLinkStartReturnsPendingCode(t *testing.T) {
	router, _, _, _ := newTestRouter(t)
	req := httptest.NewRequest(http.MethodPost, "/api/adapter/link/start", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got struct {
		Code      string `json:"code"`
		ExpiresAt string `json:"expiresAt"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("unmarshalling: %v", err)
	}
	if got.Code == "" || got.ExpiresAt == "" {
		t.Fatalf("expected non-empty code and expiresAt, got %+v", got)
	}
}

func TestLinkPollReturnsPendingBeforeConfirm(t *testing.T) {
	router, _, _, _ := newTestRouter(t)
	startRec := httptest.NewRecorder()
	router.ServeHTTP(startRec, httptest.NewRequest(http.MethodPost, "/api/adapter/link/start", nil))
	var started struct {
		Code string `json:"code"`
	}
	json.Unmarshal(startRec.Body.Bytes(), &started)

	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/api/adapter/link/poll?code="+started.Code, nil))
	if rec.Code != http.StatusAccepted {
		t.Fatalf("expected 202 pending, got %d: %s", rec.Code, rec.Body.String())
	}
}

func TestLinkConfirmThenPollReturnsTokenOnce(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	startRec := httptest.NewRecorder()
	router.ServeHTTP(startRec, httptest.NewRequest(http.MethodPost, "/api/adapter/link/start", nil))
	var started struct {
		Code string `json:"code"`
	}
	json.Unmarshal(startRec.Body.Bytes(), &started)

	confirmBody, _ := json.Marshal(map[string]string{"code": started.Code})
	confirmReq := httptest.NewRequest(http.MethodPost, "/api/players/me/link-device", bytes.NewReader(confirmBody))
	confirmReq.AddCookie(cookie)
	confirmRec := httptest.NewRecorder()
	router.ServeHTTP(confirmRec, confirmReq)
	if confirmRec.Code != http.StatusOK {
		t.Fatalf("confirm: expected 200, got %d: %s", confirmRec.Code, confirmRec.Body.String())
	}

	pollRec := httptest.NewRecorder()
	router.ServeHTTP(pollRec, httptest.NewRequest(http.MethodGet, "/api/adapter/link/poll?code="+started.Code, nil))
	if pollRec.Code != http.StatusOK {
		t.Fatalf("first poll after confirm: expected 200 with token, got %d: %s", pollRec.Code, pollRec.Body.String())
	}
	var claimed struct {
		Token    string `json:"token"`
		PlayerID string `json:"playerId"`
	}
	json.Unmarshal(pollRec.Body.Bytes(), &claimed)
	if claimed.Token == "" || claimed.PlayerID != player.ID {
		t.Fatalf("expected token + correct playerId, got %+v", claimed)
	}

	secondPollRec := httptest.NewRecorder()
	router.ServeHTTP(secondPollRec, httptest.NewRequest(http.MethodGet, "/api/adapter/link/poll?code="+started.Code, nil))
	if secondPollRec.Code != http.StatusGone {
		t.Fatalf("second poll after claim: expected 410, got %d", secondPollRec.Code)
	}
}
```

- [ ] **Step 2: Run to verify failure**

Run: `cd vault && go test ./internal/api/... -run TestLink -v`
Expected: FAIL (404s — routes don't exist yet)

- [ ] **Step 3: Implement**

```go
package api

import (
	"encoding/json"
	"net/http"
	"time"

	"github.com/alexedwards/scs/v2"
	"github.com/google/uuid"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

type AdapterLinkHandler struct {
	Sessions *scs.SessionManager
	Queries  *db.Queries
}

func generateLinkCode() string {
	// 8 hex chars from a UUID's first bytes — enough entropy for a
	// 10-minute-TTL, single-use, self-hosted-scale code.
	return uuid.NewString()[:8]
}

func (h *AdapterLinkHandler) Start(w http.ResponseWriter, r *http.Request) {
	link, err := h.Queries.CreateDeviceLink(r.Context(), db.CreateDeviceLinkParams{
		Code:      generateLinkCode(),
		ExpiresAt: time.Now().Add(10 * time.Minute),
	})
	if err != nil {
		http.Error(w, "failed to create device link", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]string{"code": link.Code, "expiresAt": link.ExpiresAt.Format(time.RFC3339)})
}

func (h *AdapterLinkHandler) Confirm(w http.ResponseWriter, r *http.Request) {
	playerID := h.Sessions.GetString(r.Context(), auth.SessionKeyPlayerID)
	var req struct {
		Code string `json:"code"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Code == "" {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	if _, err := h.Queries.ConfirmDeviceLink(r.Context(), db.ConfirmDeviceLinkParams{PlayerID: playerID, Code: req.Code}); err != nil {
		http.Error(w, "invalid or expired code", http.StatusBadRequest)
		return
	}
	w.WriteHeader(http.StatusOK)
}

func (h *AdapterLinkHandler) Poll(w http.ResponseWriter, r *http.Request) {
	code := r.URL.Query().Get("code")
	link, err := h.Queries.GetDeviceLinkByCode(r.Context(), code)
	if err != nil {
		http.Error(w, "unknown code", http.StatusNotFound)
		return
	}

	switch link.Status {
	case "Pending":
		w.WriteHeader(http.StatusAccepted)
		json.NewEncoder(w).Encode(map[string]string{"status": "pending"})
	case "Confirmed":
		raw, hash, err := auth.GenerateAdapterToken()
		if err != nil {
			http.Error(w, "failed to issue token", http.StatusInternalServerError)
			return
		}
		if _, err := h.Queries.CreateAdapterToken(r.Context(), db.CreateAdapterTokenParams{
			TokenHash: hash, PlayerID: link.PlayerID.String, Label: "Minecraft mod",
		}); err != nil {
			http.Error(w, "failed to issue token", http.StatusInternalServerError)
			return
		}
		if _, err := h.Queries.ClaimDeviceLink(r.Context(), code); err != nil {
			http.Error(w, "failed to claim link", http.StatusInternalServerError)
			return
		}
		writeJSON(w, map[string]string{"token": raw, "playerId": link.PlayerID.String})
	default: // Claimed or Expired
		http.Error(w, "code already used or expired", http.StatusGone)
	}
}
```

Note: `link.PlayerID` is a `sql.NullString` (the column is nullable until confirmed) — `.String` is correct here since this branch only runs once `status == "Confirmed"`, which `ConfirmDeviceLink`'s `WHERE` clause guarantees has a non-null `player_id`.

- [ ] **Step 4: Wire routes into `router.go`**

Add to `NewRouter`, inside the existing `r.Route("/api", ...)` block but note `link/start` and `link/poll` must sit **outside** the `RequireAdapterTokenOrSession` group (no auth exists yet at that point):

```go
adapterLinkHandler := &AdapterLinkHandler{Sessions: deps.Sessions, Queries: deps.Queries}
r.Post("/api/adapter/link/start", adapterLinkHandler.Start)
r.Get("/api/adapter/link/poll", adapterLinkHandler.Poll)
r.Route("/api", func(r chi.Router) {
	r.Use(auth.RequireAdapterTokenOrSession(deps.Sessions, deps.Queries))
	// ...existing routes...
	r.Post("/players/me/link-device", adapterLinkHandler.Confirm)
})
```

(Adjust exact placement to match `router.go`'s real current structure — the two unauthenticated routes must be registered on `r` directly, not inside the `RequireAdapterTokenOrSession`-guarded `/api` sub-router.)

- [ ] **Step 5: Run to verify pass**

Run: `cd vault && go test ./internal/api/... -v`
Expected: PASS (all `api` package tests)

- [ ] **Step 6: Commit**

```bash
git add vault/internal/api/adapterlink.go vault/internal/api/adapterlink_test.go vault/internal/api/router.go
git commit -m "feat(vault): add device-code linking flow for adapter auth"
```

**Suggested model:** standard (auth-adjacent, multi-endpoint state machine).
**Human checkpoint:** none.

---

## Task 5: Minecraft item catalog lookups

**Files:**
- Create: `vault/internal/catalog/catalog.go`
- Test: `vault/internal/catalog/catalog_test.go`

**Interfaces:**
- Consumes: `db.Queries.{GetGameItemMappingByNativeID,GetGameItemMappingByReverseKey}` (Task 1).
- Produces: `func ForwardLookup(ctx context.Context, q *db.Queries, gameID, nativeItemID string) (db.GameItemMapping, error)`, `func ReverseLookup(ctx context.Context, q *db.Queries, gameID, category, subcategory, material string) (db.GameItemMapping, error)` — thin wrappers, but give Task 8/9 a single named seam to mock/reason about instead of calling sqlc directly, and are where a "not found → typed sentinel error" translation lives.

- [ ] **Step 1: Write the failing tests**

```go
package catalog

import (
	"database/sql"
	"path/filepath"
	"testing"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

func newTestQueries(t *testing.T) *db.Queries {
	t.Helper()
	sqlDB, err := sql.Open("sqlite", filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	t.Cleanup(func() { sqlDB.Close() })
	if err := migrations.Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}
	return db.New(sqlDB)
}

func TestForwardLookupFindsSeededDiamondSword(t *testing.T) {
	q := newTestQueries(t)
	mapping, err := ForwardLookup(t.Context(), q, "minecraft", "minecraft:diamond_sword")
	if err != nil {
		t.Fatalf("ForwardLookup: %v", err)
	}
	if mapping.Category != "Weapon" || mapping.Subcategory != "Sword" || mapping.BaseTier != 7 {
		t.Errorf("got %+v, want Category=Weapon Subcategory=Sword BaseTier=7", mapping)
	}
}

func TestForwardLookupReturnsErrNotFoundForUnknownItem(t *testing.T) {
	q := newTestQueries(t)
	if _, err := ForwardLookup(t.Context(), q, "minecraft", "minecraft:not_a_real_item"); err != ErrNotFound {
		t.Errorf("expected ErrNotFound, got %v", err)
	}
}

func TestReverseLookupFindsSeededDiamondSword(t *testing.T) {
	q := newTestQueries(t)
	mapping, err := ReverseLookup(t.Context(), q, "minecraft", "Weapon", "Sword", "Diamond")
	if err != nil {
		t.Fatalf("ReverseLookup: %v", err)
	}
	if mapping.NativeItemID != "minecraft:diamond_sword" {
		t.Errorf("got NativeItemID=%q, want minecraft:diamond_sword", mapping.NativeItemID)
	}
}

func TestReverseLookupFindsSeededMaterialWithNoMaterialField(t *testing.T) {
	// Cobblestone: category=BuildingBlock, subcategory=Cobblestone, material=NULL.
	q := newTestQueries(t)
	mapping, err := ReverseLookup(t.Context(), q, "minecraft", "BuildingBlock", "Cobblestone", "")
	if err != nil {
		t.Fatalf("ReverseLookup: %v", err)
	}
	if mapping.NativeItemID != "minecraft:cobblestone" {
		t.Errorf("got NativeItemID=%q, want minecraft:cobblestone", mapping.NativeItemID)
	}
}
```

- [ ] **Step 2: Run to verify failure**

Run: `cd vault && go test ./internal/catalog/... -v`
Expected: FAIL (package doesn't exist)

- [ ] **Step 3: Implement**

```go
package catalog

import (
	"context"
	"database/sql"
	"errors"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

var ErrNotFound = errors.New("catalog: item not found")

func ForwardLookup(ctx context.Context, q *db.Queries, gameID, nativeItemID string) (db.GameItemMapping, error) {
	mapping, err := q.GetGameItemMappingByNativeID(ctx, db.GetGameItemMappingByNativeIDParams{
		GameID: gameID, NativeItemID: nativeItemID,
	})
	if errors.Is(err, sql.ErrNoRows) {
		return db.GameItemMapping{}, ErrNotFound
	}
	return mapping, err
}

func ReverseLookup(ctx context.Context, q *db.Queries, gameID, category, subcategory, material string) (db.GameItemMapping, error) {
	mapping, err := q.GetGameItemMappingByReverseKey(ctx, db.GetGameItemMappingByReverseKeyParams{
		GameID: gameID, Category: category, Subcategory: subcategory,
		Material: sql.NullString{String: material, Valid: material != ""},
	})
	if errors.Is(err, sql.ErrNoRows) {
		return db.GameItemMapping{}, ErrNotFound
	}
	return mapping, err
}
```

(Exact generated param-struct field names — `GetGameItemMappingByNativeIDParams` etc. — come from Task 1's `sqlc generate` output; open `vault/internal/db/queries.sql.go` after Task 1 to confirm before writing this task, and adjust field names to match if sqlc named them differently.)

- [ ] **Step 4: Run to verify pass**

Run: `cd vault && go test ./internal/catalog/... -v`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add vault/internal/catalog/catalog.go vault/internal/catalog/catalog_test.go
git commit -m "feat(vault): add Minecraft item catalog forward/reverse lookups"
```

**Suggested model:** cheap/haiku (thin wrapper, complete spec, one file — but flag the param-struct-name caveat above when dispatching).
**Human checkpoint:** none.

---

## Task 6: Admin catalog CRUD

**Files:**
- Create: `vault/internal/api/admincatalog.go`
- Test: `vault/internal/api/admincatalog_test.go`
- Modify: `vault/internal/api/router.go` (admin router)

**Interfaces:**
- Consumes: `db.Queries.{ListGameItemMappings,DeleteGameItemMappings,CreateGameItemMapping}` (Task 1).
- Produces: `AdminCatalogHandler` with `List`, `Replace` — mirrors `AdminHandler`'s `GetEconomyConfig`/`PutEconomyConfig` shape in `vault/internal/api/admin.go`.

- [ ] **Step 1: Write the failing tests**

```go
package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestAdminCatalogListReturnsSeededMappings(t *testing.T) {
	router := newAdminTestRouter(t, map[string]struct{}{"discord-admin": {}}) // see Step 3 below
	req := httptest.NewRequest(http.MethodGet, "/admin/game-item-mappings/minecraft", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got []struct {
		NativeItemID string `json:"nativeItemId"`
	}
	json.Unmarshal(rec.Body.Bytes(), &got)
	if len(got) == 0 {
		t.Fatal("expected seeded mappings, got none")
	}
}

func TestAdminCatalogReplaceOverwritesRows(t *testing.T) {
	router := newAdminTestRouter(t, map[string]struct{}{"discord-admin": {}})
	body, _ := json.Marshal([]map[string]any{
		{"nativeItemId": "minecraft:custom_item", "category": "Material", "subcategory": "Custom", "baseTier": 1},
	})
	req := httptest.NewRequest(http.MethodPut, "/admin/game-item-mappings/minecraft", bytes.NewReader(body))
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	listRec := httptest.NewRecorder()
	router.ServeHTTP(listRec, httptest.NewRequest(http.MethodGet, "/admin/game-item-mappings/minecraft", nil))
	var got []struct {
		NativeItemID string `json:"nativeItemId"`
	}
	json.Unmarshal(listRec.Body.Bytes(), &got)
	if len(got) != 1 || got[0].NativeItemID != "minecraft:custom_item" {
		t.Fatalf("expected replace to fully overwrite rows, got %+v", got)
	}
}
```

- [ ] **Step 2: Add the `newAdminTestRouter` helper if `admin_test.go` doesn't already have one**

Check `vault/internal/api/admin_test.go` first. If it builds its admin router inline per-test rather than via a shared helper, add this helper there (not in the new file) so both old and new admin tests share it:

```go
func newAdminTestRouter(t *testing.T, allowlist map[string]struct{}) http.Handler {
	t.Helper()
	_, _, queries, _ := newTestRouter(t) // reuses router_test.go's DB/migrations setup
	return NewAdminRouter(Dependencies{Queries: queries, AdminAllowlist: allowlist, Sessions: scs.New()})
}
```

Note: `NewAdminRouter` requires `auth.RequireSession` + `auth.RequireAdmin` to pass — since `admin_test.go`'s existing tests already establish the pattern for seeding an admin session (see its `TestRequireAdminAllowsPlayerOnAllowlist`-adjacent setup in `router_test.go`/`admin_test.go`), reuse that exact pattern here: seed a player with `DiscordID: "discord-admin"` and a session cookie before each request in the tests above, attaching the cookie the same way `seedSession` does elsewhere. (Revise the two tests above to seed and attach that cookie — the versions shown omit it for brevity; do not skip it, `RequireAdmin` will 403 without it.)

- [ ] **Step 3: Run to verify failure**

Run: `cd vault && go test ./internal/api/... -run TestAdminCatalog -v`
Expected: FAIL (404s / undefined handler)

- [ ] **Step 4: Implement**

```go
package api

import (
	"encoding/json"
	"net/http"

	"github.com/go-chi/chi/v5"
	"github.com/google/uuid"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

type AdminCatalogHandler struct {
	Queries *db.Queries
}

type gameItemMappingResponse struct {
	NativeItemID  string `json:"nativeItemId"`
	Category      string `json:"category"`
	Subcategory   string `json:"subcategory"`
	BaseTier      int64  `json:"baseTier"`
	Material      string `json:"material,omitempty"`
	Element       string `json:"element,omitempty"`
	MaxDurability *int64 `json:"maxDurability,omitempty"`
}

func toGameItemMappingResponse(m db.GameItemMapping) gameItemMappingResponse {
	resp := gameItemMappingResponse{
		NativeItemID: m.NativeItemID, Category: m.Category, Subcategory: m.Subcategory,
		BaseTier: m.BaseTier, Material: m.Material.String, Element: m.Element.String,
	}
	if m.MaxDurability.Valid {
		resp.MaxDurability = &m.MaxDurability.Int64
	}
	return resp
}

func (h *AdminCatalogHandler) List(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	rows, err := h.Queries.ListGameItemMappings(r.Context(), gameID)
	if err != nil {
		http.Error(w, "failed to load catalog", http.StatusInternalServerError)
		return
	}
	resp := make([]gameItemMappingResponse, 0, len(rows))
	for _, row := range rows {
		resp = append(resp, toGameItemMappingResponse(row))
	}
	writeJSON(w, resp)
}

func (h *AdminCatalogHandler) Replace(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	var req []gameItemMappingResponse
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	if err := h.Queries.DeleteGameItemMappings(r.Context(), gameID); err != nil {
		http.Error(w, "failed to clear existing catalog", http.StatusInternalServerError)
		return
	}
	for _, m := range req {
		var maxDur sql.NullInt64
		if m.MaxDurability != nil {
			maxDur = sql.NullInt64{Int64: *m.MaxDurability, Valid: true}
		}
		if _, err := h.Queries.CreateGameItemMapping(r.Context(), db.CreateGameItemMappingParams{
			ID: uuid.NewString(), GameID: gameID, NativeItemID: m.NativeItemID,
			Category: m.Category, Subcategory: m.Subcategory, BaseTier: m.BaseTier,
			Material:      sql.NullString{String: m.Material, Valid: m.Material != ""},
			Element:       sql.NullString{String: m.Element, Valid: m.Element != ""},
			MaxDurability: maxDur,
		}); err != nil {
			http.Error(w, "failed to write catalog", http.StatusInternalServerError)
			return
		}
	}
	w.WriteHeader(http.StatusOK)
}
```

Add `"database/sql"` to the imports. This isn't wrapped in a transaction: `DeleteGameItemMappings` + N `CreateGameItemMapping` calls is the same "replace whole table" shape `PutEconomyConfig` uses for a single row, but here it's several rows — a crash mid-loop leaves a partial catalog. Note this as a known gap the reviewer should confirm is acceptable at this project's scale (an admin retuning the catalog is a rare, operator-only action, not a player-facing hot path) rather than silently wrapping it in a transaction without flagging the trade-off.

- [ ] **Step 5: Wire routes into `NewAdminRouter`**

```go
adminCatalogHandler := &AdminCatalogHandler{Queries: deps.Queries}
r.Get("/admin/game-item-mappings/{gameId}", adminCatalogHandler.List)
r.Put("/admin/game-item-mappings/{gameId}", adminCatalogHandler.Replace)
```
(inside the existing `r.Group` that already applies `RequireSession` + `RequireAdmin`.)

- [ ] **Step 6: Run to verify pass**

Run: `cd vault && go test ./internal/api/... -v`
Expected: PASS

- [ ] **Step 7: Commit**

```bash
git add vault/internal/api/admincatalog.go vault/internal/api/admincatalog_test.go vault/internal/api/admin_test.go vault/internal/api/router.go
git commit -m "feat(vault): add admin CRUD for the Minecraft item catalog"
```

**Suggested model:** standard (mirrors an existing pattern, but the missing-transaction trade-off needs judgment, not rote copying).
**Human checkpoint:** none.

---

## Task 7: Import endpoint

**Files:**
- Create: `vault/internal/api/itemsimport.go`
- Test: `vault/internal/api/itemsimport_test.go`
- Modify: `vault/internal/api/router.go`

**Interfaces:**
- Consumes: `catalog.ForwardLookup` (Task 5), `economy.{ComputeTier,HasCapacity}` (Task 2, existing), `db.Queries.CountStoredItemsByOwner` (existing) — needs a new `CreateCanonicalItem` sqlc query (add now, see Step 3).
- Produces: `POST /api/players/me/items/import`, response shape `{imported: CanonicalItem[], rejected: [{nativeItemId, reason}]}` matching the spec's Import Endpoint section verbatim.

- [ ] **Step 1: Add the missing `CreateCanonicalItem` query**

Append to `vault/db/queries.sql` (no `canonical_items` insert query exists yet — Phase 0 only ever seeded rows directly in tests, per `router_test.go`'s comment on `TestMyItemsReturnsSeededItems`):

```sql
-- name: CreateCanonicalItem :one
INSERT INTO canonical_items
    (id, owner_id, category, subcategory, tier, material, stats_json, quantity, origin_game, origin_item_id, tags_json)
VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
RETURNING *;
```

Run: `cd vault && sqlc generate`

- [ ] **Step 2: Write the failing tests**

```go
package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

func TestImportMintsCanonicalItemWithComputedTier(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items": []map[string]any{
			{
				"nativeItemId":      "minecraft:diamond_sword",
				"quantity":          1,
				"currentDurability": 1561,
				"maxDurability":     1561,
				"enchantments":      []map[string]any{{"id": "sharpness", "level": 5}, {"id": "unbreaking", "level": 3}},
			},
		},
	})
	req := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got struct {
		Imported []struct {
			Tier int64    `json:"tier"`
			Tags []string `json:"tags"`
		} `json:"imported"`
		Rejected []any `json:"rejected"`
	}
	json.Unmarshal(rec.Body.Bytes(), &got)
	if len(got.Imported) != 1 {
		t.Fatalf("expected 1 imported item, got %d (rejected: %v)", len(got.Imported), got.Rejected)
	}
	// baseTier 7 + floor((5+3)/2) = 11, capped at 10.
	if got.Imported[0].Tier != 10 {
		t.Errorf("expected tier 10, got %d", got.Imported[0].Tier)
	}
	hasSharpnessTag := false
	for _, tag := range got.Imported[0].Tags {
		if tag == "enchant:sharpness:5" {
			hasSharpnessTag = true
		}
	}
	if !hasSharpnessTag {
		t.Errorf("expected tags to include enchant:sharpness:5, got %v", got.Imported[0].Tags)
	}
}

func TestImportRejectsUnknownNativeItem(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items":  []map[string]any{{"nativeItemId": "minecraft:not_a_real_item", "quantity": 1}},
	})
	req := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	var got struct {
		Imported []any `json:"imported"`
		Rejected []struct {
			NativeItemID string `json:"nativeItemId"`
			Reason       string `json:"reason"`
		} `json:"rejected"`
	}
	json.Unmarshal(rec.Body.Bytes(), &got)
	if len(got.Imported) != 0 || len(got.Rejected) != 1 || got.Rejected[0].Reason != "unsupported item" {
		t.Fatalf("expected 1 rejection with reason 'unsupported item', got imported=%v rejected=%v", got.Imported, got.Rejected)
	}
}

func TestImportRejectsWhenVaultFull(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 0}) // no room
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items":  []map[string]any{{"nativeItemId": "minecraft:cobblestone", "quantity": 64}},
	})
	req := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	var got struct {
		Rejected []struct{ Reason string } `json:"rejected"`
	}
	json.Unmarshal(rec.Body.Bytes(), &got)
	if len(got.Rejected) != 1 || got.Rejected[0].Reason != "vault full" {
		t.Fatalf("expected rejection with reason 'vault full', got %+v", got.Rejected)
	}
}
```

- [ ] **Step 3: Run to verify failure**

Run: `cd vault && go test ./internal/api/... -run TestImport -v`
Expected: FAIL

- [ ] **Step 4: Implement**

```go
package api

import (
	"database/sql"
	"encoding/json"
	"fmt"
	"net/http"

	"github.com/alexedwards/scs/v2"
	"github.com/google/uuid"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/catalog"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/economy"
	"github.com/nate-griff/MMO-CPG/vault/internal/models"
)

type ItemsImportHandler struct {
	Sessions *scs.SessionManager
	Queries  *db.Queries
}

type enchantment struct {
	ID    string `json:"id"`
	Level int64  `json:"level"`
}

type importItemRequest struct {
	NativeItemID      string        `json:"nativeItemId"`
	Quantity          int64         `json:"quantity"`
	CurrentDurability *int64        `json:"currentDurability,omitempty"`
	MaxDurability     *int64        `json:"maxDurability,omitempty"`
	Enchantments      []enchantment `json:"enchantments,omitempty"`
}

type importRejection struct {
	NativeItemID string `json:"nativeItemId"`
	Reason       string `json:"reason"`
}

func (h *ItemsImportHandler) Import(w http.ResponseWriter, r *http.Request) {
	playerID := h.Sessions.GetString(r.Context(), auth.SessionKeyPlayerID)
	var req struct {
		GameID string              `json:"gameId"`
		Items  []importItemRequest `json:"items"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}

	imported := []models.CanonicalItem{}
	rejected := []importRejection{}

	for _, item := range req.Items {
		mapping, err := catalog.ForwardLookup(r.Context(), h.Queries, req.GameID, item.NativeItemID)
		if err != nil {
			rejected = append(rejected, importRejection{NativeItemID: item.NativeItemID, Reason: "unsupported item"})
			continue
		}

		used, err := h.Queries.CountStoredItemsByOwner(r.Context(), playerID)
		if err != nil {
			http.Error(w, "failed to check vault capacity", http.StatusInternalServerError)
			return
		}
		cap, err := h.Queries.GetVaultCapacityByPlayerID(r.Context(), playerID)
		if err != nil {
			http.Error(w, "failed to load vault capacity", http.StatusInternalServerError)
			return
		}
		if !economy.HasCapacity(used, cap.Slots) {
			rejected = append(rejected, importRejection{NativeItemID: item.NativeItemID, Reason: "vault full"})
			continue
		}

		var enchantLevels []int64
		tags := []string{}
		for _, e := range item.Enchantments {
			enchantLevels = append(enchantLevels, e.Level)
			tags = append(tags, fmt.Sprintf("enchant:%s:%d", e.ID, e.Level))
		}
		tier := economy.ComputeTier(mapping.BaseTier, enchantLevels)

		stats := models.Stats{}
		if item.CurrentDurability != nil && item.MaxDurability != nil && *item.MaxDurability > 0 {
			durability := float64(*item.CurrentDurability) / float64(*item.MaxDurability)
			stats.Durability = &durability
		}
		statsJSON, err := json.Marshal(stats)
		if err != nil {
			http.Error(w, "failed to encode item stats", http.StatusInternalServerError)
			return
		}
		tagsJSON, err := json.Marshal(tags)
		if err != nil {
			http.Error(w, "failed to encode item tags", http.StatusInternalServerError)
			return
		}

		quantity := item.Quantity
		if quantity < 1 {
			quantity = 1
		}
		row, err := h.Queries.CreateCanonicalItem(r.Context(), db.CreateCanonicalItemParams{
			ID: uuid.NewString(), OwnerID: playerID, Category: mapping.Category, Subcategory: mapping.Subcategory,
			Tier: tier, Material: mapping.Material, StatsJson: string(statsJSON), Quantity: quantity,
			OriginGame: req.GameID, OriginItemID: item.NativeItemID, TagsJson: string(tagsJSON),
		})
		if err != nil {
			http.Error(w, "failed to mint item", http.StatusInternalServerError)
			return
		}
		canonicalItem, err := models.CanonicalItemFromDB(row)
		if err != nil {
			http.Error(w, "failed to convert minted item", http.StatusInternalServerError)
			return
		}
		imported = append(imported, canonicalItem)
	}

	writeJSON(w, map[string]any{"imported": imported, "rejected": rejected})
}
```

Add `"database/sql"` only if unused-import errors surface; the snippet above doesn't directly reference `sql`, so omit it unless a later edit needs it.

- [ ] **Step 5: Wire route into `NewRouter`**

```go
itemsImportHandler := &ItemsImportHandler{Sessions: deps.Sessions, Queries: deps.Queries}
// inside the RequireAdapterTokenOrSession-guarded /api group:
r.Post("/players/me/items/import", itemsImportHandler.Import)
```

- [ ] **Step 6: Run to verify pass**

Run: `cd vault && go test ./internal/api/... -v`
Expected: PASS

- [ ] **Step 7: Commit**

```bash
git add vault/db/queries.sql vault/internal/db vault/internal/api/itemsimport.go vault/internal/api/itemsimport_test.go vault/internal/api/router.go
git commit -m "feat(vault): add item import endpoint with tier/enchantment handling"
```

**Suggested model:** standard (multi-file integration: catalog + economy + models + capacity check in one handler).
**Human checkpoint:** none.

---

## Task 8: Eligibility + checkout session create/get/active

**Files:**
- Modify: `vault/db/queries.sql` (append)
- Create: `vault/internal/api/sessions.go`
- Test: `vault/internal/api/sessions_test.go`
- Modify: `vault/internal/api/router.go`

**Interfaces:**
- Produces: `SessionsHandler` with `Eligibility`, `Create`, `Get`, `Active`. Routes: `POST /api/games/{gameId}/eligibility`, `POST /api/sessions`, `GET /api/sessions/{id}`, `GET /api/players/me/sessions/active`.

- [ ] **Step 1: Append sqlc queries**

```sql
-- name: ListImportRulesByGameID :many
SELECT * FROM import_rules WHERE game_id = ?;

-- name: ListItemsByOwnerAndVaultState :many
SELECT * FROM canonical_items WHERE owner_id = ? AND vault_state = ? ORDER BY created_at;

-- name: GetCanonicalItemByID :one
SELECT * FROM canonical_items WHERE id = ?;

-- name: CreateCheckoutSession :one
INSERT INTO checkout_sessions (id, player_id, game_id, item_ids_json) VALUES (?, ?, ?, ?) RETURNING *;

-- name: GetCheckoutSessionByID :one
SELECT * FROM checkout_sessions WHERE id = ?;

-- name: GetActiveCheckoutSessionByPlayerAndGame :one
SELECT * FROM checkout_sessions WHERE player_id = ? AND game_id = ? AND status = 'Active' ORDER BY started_at DESC LIMIT 1;

-- name: UpdateCanonicalItemCheckedOut :one
UPDATE canonical_items
SET vault_state = 'CheckedOut', checked_out_to_game_id = sqlc.arg(game_id), checked_out_to_session_id = sqlc.arg(session_id)
WHERE id = sqlc.arg(id)
RETURNING *;
```

Run: `cd vault && sqlc generate`

- [ ] **Step 2: Write the failing tests**

```go
package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// seedStoredDiamondSword inserts a Stored diamond sword owned by playerID,
// tier 7 (matches the Task 1 seed data's diamond_sword base_tier — the
// eligibility/session tests below rely on this exact tier for the
// max_tier=10 check to pass).
func seedStoredDiamondSword(t *testing.T, sqlDB interface {
	Exec(string, ...any) (interface{ RowsAffected() (int64, error) }, error)
}, id, ownerID string) {
	t.Helper()
}

func TestEligibilityMarksSeededMinecraftItemEligible(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	const insertItem = `INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, stats_json, origin_game, origin_item_id, tags_json, vault_state)
		VALUES (?, ?, 'Weapon', 'Sword', 7, '{}', 'minecraft', 'minecraft:diamond_sword', '[]', 'Stored')`
	if _, err := sqlDB.Exec(insertItem, "item-1", player.ID); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodPost, "/api/games/minecraft/eligibility", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got []struct {
		ItemID   string `json:"itemId"`
		Eligible bool   `json:"eligible"`
		Reason   string `json:"reason"`
	}
	json.Unmarshal(rec.Body.Bytes(), &got)
	if len(got) != 1 || !got[0].Eligible {
		t.Fatalf("expected 1 eligible item, got %+v", got)
	}
}

func TestCreateSessionChecksOutItems(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	const insertItem = `INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, stats_json, origin_game, origin_item_id, tags_json, vault_state)
		VALUES (?, ?, 'Weapon', 'Sword', 7, '{}', 'minecraft', 'minecraft:diamond_sword', '[]', 'Stored')`
	if _, err := sqlDB.Exec(insertItem, "item-1", player.ID); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": []string{"item-1"}})
	req := httptest.NewRequest(http.MethodPost, "/api/sessions", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var created struct {
		ID string `json:"id"`
	}
	json.Unmarshal(rec.Body.Bytes(), &created)

	item, err := queries.GetCanonicalItemByID(t.Context(), "item-1")
	if err != nil {
		t.Fatalf("GetCanonicalItemByID: %v", err)
	}
	if item.VaultState != "CheckedOut" {
		t.Errorf("expected item vault_state=CheckedOut, got %q", item.VaultState)
	}

	getReq := httptest.NewRequest(http.MethodGet, "/api/sessions/"+created.ID, nil)
	getReq.AddCookie(cookie)
	getRec := httptest.NewRecorder()
	router.ServeHTTP(getRec, getReq)
	if getRec.Code != http.StatusOK {
		t.Fatalf("GET session: expected 200, got %d: %s", getRec.Code, getRec.Body.String())
	}
	var session struct {
		Items []struct {
			NativeItemID string `json:"nativeItemId"`
		} `json:"items"`
	}
	json.Unmarshal(getRec.Body.Bytes(), &session)
	if len(session.Items) != 1 || session.Items[0].NativeItemID != "minecraft:diamond_sword" {
		t.Fatalf("expected 1 item resolved to minecraft:diamond_sword, got %+v", session.Items)
	}

	activeReq := httptest.NewRequest(http.MethodGet, "/api/players/me/sessions/active?gameId=minecraft", nil)
	activeReq.AddCookie(cookie)
	activeRec := httptest.NewRecorder()
	router.ServeHTTP(activeRec, activeReq)
	if activeRec.Code != http.StatusOK {
		t.Fatalf("active session lookup: expected 200, got %d: %s", activeRec.Code, activeRec.Body.String())
	}
}
```

Delete the unused `seedStoredDiamondSword` stub above before committing — it was scaffolding while drafting the tests and both real tests seed inline instead; leaving dead code in a test file is exactly the kind of thing task review will flag.

- [ ] **Step 3: Run to verify failure**

Run: `cd vault && go test ./internal/api/... -run "TestEligibility|TestCreateSession" -v`
Expected: FAIL

- [ ] **Step 4: Implement**

```go
package api

import (
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"

	"github.com/alexedwards/scs/v2"
	"github.com/go-chi/chi/v5"
	"github.com/google/uuid"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/catalog"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/models"
)

type SessionsHandler struct {
	Sessions *scs.SessionManager
	Queries  *db.Queries
	DB       *sql.DB
}

type eligibilityResult struct {
	ItemID   string `json:"itemId"`
	Eligible bool   `json:"eligible"`
	Reason   string `json:"reason,omitempty"`
}

// evaluateEligibility applies Architecture's ImportRule default: a category
// with no seeded rule row is denied, not allowed (see the spec's "ImportRule
// default clarified" note).
func evaluateEligibility(item models.CanonicalItem, rules []db.ImportRule) eligibilityResult {
	for _, rule := range rules {
		if rule.Category != item.Category {
			continue
		}
		if rule.Allowed == 0 {
			return eligibilityResult{ItemID: item.ID, Eligible: false, Reason: "category not accepted"}
		}
		if rule.MaxTier.Valid && item.Tier > rule.MaxTier.Int64 {
			return eligibilityResult{ItemID: item.ID, Eligible: false, Reason: "tier too high"}
		}
		return eligibilityResult{ItemID: item.ID, Eligible: true}
	}
	return eligibilityResult{ItemID: item.ID, Eligible: false, Reason: "category not accepted"}
}

func (h *SessionsHandler) Eligibility(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	playerID := h.Sessions.GetString(r.Context(), auth.SessionKeyPlayerID)

	storedRows, err := h.Queries.ListItemsByOwnerAndVaultState(r.Context(), db.ListItemsByOwnerAndVaultStateParams{OwnerID: playerID, VaultState: "Stored"})
	if err != nil {
		http.Error(w, "failed to load items", http.StatusInternalServerError)
		return
	}
	items, err := models.CanonicalItemsFromDB(storedRows)
	if err != nil {
		http.Error(w, "failed to convert items", http.StatusInternalServerError)
		return
	}
	rules, err := h.Queries.ListImportRulesByGameID(r.Context(), gameID)
	if err != nil {
		http.Error(w, "failed to load import rules", http.StatusInternalServerError)
		return
	}

	results := make([]eligibilityResult, 0, len(items))
	for _, item := range items {
		results = append(results, evaluateEligibility(item, rules))
	}
	writeJSON(w, results)
}

func (h *SessionsHandler) Create(w http.ResponseWriter, r *http.Request) {
	playerID := h.Sessions.GetString(r.Context(), auth.SessionKeyPlayerID)
	var req struct {
		GameID  string   `json:"gameId"`
		ItemIDs []string `json:"itemIds"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.GameID == "" || len(req.ItemIDs) == 0 {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}

	tx, err := h.DB.BeginTx(r.Context(), nil)
	if err != nil {
		http.Error(w, "failed to start transaction", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)

	// Re-validate ownership + Stored state + eligibility server-side —
	// never trust that the client only submits what an earlier
	// /eligibility call showed it.
	rules, err := txQueries.ListImportRulesByGameID(r.Context(), req.GameID)
	if err != nil {
		http.Error(w, "failed to load import rules", http.StatusInternalServerError)
		return
	}
	for _, itemID := range req.ItemIDs {
		row, err := txQueries.GetCanonicalItemByID(r.Context(), itemID)
		if err != nil || row.OwnerID != playerID || row.VaultState != "Stored" {
			http.Error(w, "one or more items are not eligible", http.StatusBadRequest)
			return
		}
		item, err := models.CanonicalItemFromDB(row)
		if err != nil {
			http.Error(w, "failed to convert item", http.StatusInternalServerError)
			return
		}
		if !evaluateEligibility(item, rules).Eligible {
			http.Error(w, "one or more items are not eligible", http.StatusBadRequest)
			return
		}
	}

	itemIDsJSON, err := json.Marshal(req.ItemIDs)
	if err != nil {
		http.Error(w, "failed to encode item ids", http.StatusInternalServerError)
		return
	}
	session, err := txQueries.CreateCheckoutSession(r.Context(), db.CreateCheckoutSessionParams{
		ID: uuid.NewString(), PlayerID: playerID, GameID: req.GameID, ItemIdsJson: string(itemIDsJSON),
	})
	if err != nil {
		http.Error(w, "failed to create session", http.StatusInternalServerError)
		return
	}
	for _, itemID := range req.ItemIDs {
		if _, err := txQueries.UpdateCanonicalItemCheckedOut(r.Context(), db.UpdateCanonicalItemCheckedOutParams{
			ID: itemID, GameID: sql.NullString{String: req.GameID, Valid: true}, SessionID: sql.NullString{String: session.ID, Valid: true},
		}); err != nil {
			http.Error(w, "failed to check out item", http.StatusInternalServerError)
			return
		}
	}
	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to commit checkout", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]string{"id": session.ID, "gameId": session.GameID, "status": session.Status})
}

type sessionItemResponse struct {
	Item              models.CanonicalItem `json:"item"`
	NativeItemID      string                `json:"nativeItemId"`
	DurabilityFraction *float64             `json:"durabilityFraction,omitempty"`
}

func (h *SessionsHandler) loadSessionItems(r *http.Request, session db.CheckoutSession) ([]sessionItemResponse, error) {
	var itemIDs []string
	if err := json.Unmarshal([]byte(session.ItemIdsJson), &itemIDs); err != nil {
		return nil, err
	}
	results := make([]sessionItemResponse, 0, len(itemIDs))
	for _, itemID := range itemIDs {
		row, err := h.Queries.GetCanonicalItemByID(r.Context(), itemID)
		if err != nil {
			return nil, err
		}
		item, err := models.CanonicalItemFromDB(row)
		if err != nil {
			return nil, err
		}
		mapping, err := catalog.ReverseLookup(r.Context(), h.Queries, session.GameID, item.Category, item.Subcategory, item.Material)
		if err != nil {
			return nil, err
		}
		results = append(results, sessionItemResponse{Item: item, NativeItemID: mapping.NativeItemID, DurabilityFraction: item.Stats.Durability})
	}
	return results, nil
}

func (h *SessionsHandler) Get(w http.ResponseWriter, r *http.Request) {
	sessionID := chi.URLParam(r, "id")
	playerID := h.Sessions.GetString(r.Context(), auth.SessionKeyPlayerID)
	session, err := h.Queries.GetCheckoutSessionByID(r.Context(), sessionID)
	if err != nil {
		http.Error(w, "session not found", http.StatusNotFound)
		return
	}
	if session.PlayerID != playerID {
		http.Error(w, "forbidden", http.StatusForbidden)
		return
	}
	items, err := h.loadSessionItems(r, session)
	if err != nil {
		http.Error(w, "failed to load session items", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]any{"id": session.ID, "gameId": session.GameID, "status": session.Status, "items": items})
}

func (h *SessionsHandler) Active(w http.ResponseWriter, r *http.Request) {
	playerID := h.Sessions.GetString(r.Context(), auth.SessionKeyPlayerID)
	gameID := r.URL.Query().Get("gameId")
	session, err := h.Queries.GetActiveCheckoutSessionByPlayerAndGame(r.Context(), db.GetActiveCheckoutSessionByPlayerAndGameParams{PlayerID: playerID, GameID: gameID})
	if errors.Is(err, sql.ErrNoRows) {
		http.Error(w, "no active session", http.StatusNotFound)
		return
	}
	if err != nil {
		http.Error(w, "failed to load active session", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]string{"id": session.ID, "gameId": session.GameID, "status": session.Status})
}
```

- [ ] **Step 5: Wire routes into `NewRouter`**

Inside the `RequireAdapterTokenOrSession`-guarded `/api` group:

```go
sessionsHandler := &SessionsHandler{Sessions: deps.Sessions, Queries: deps.Queries, DB: deps.DB}
r.Post("/games/{gameId}/eligibility", sessionsHandler.Eligibility)
r.Post("/sessions", sessionsHandler.Create)
r.Get("/sessions/{id}", sessionsHandler.Get)
r.Get("/players/me/sessions/active", sessionsHandler.Active)
```

- [ ] **Step 6: Run to verify pass**

Run: `cd vault && go test ./internal/api/... -v`
Expected: PASS

- [ ] **Step 7: Commit**

```bash
git add vault/db/queries.sql vault/internal/db vault/internal/api/sessions.go vault/internal/api/sessions_test.go vault/internal/api/router.go
git commit -m "feat(vault): add eligibility check and checkout session create/get/active"
```

**Suggested model:** most capable (transactional multi-row state change with server-side re-validation; getting the eligibility-default and re-validation logic wrong is a real dupe-risk surface).
**Human checkpoint:** none.

---

## Task 9: Heartbeat + reconcile

**Files:**
- Modify: `vault/db/queries.sql` (append)
- Modify: `vault/internal/api/sessions.go`
- Modify: `vault/internal/api/sessions_test.go`
- Modify: `vault/internal/api/router.go`

**Interfaces:**
- Consumes: everything from Task 8.
- Produces: `SessionsHandler.Heartbeat`, `SessionsHandler.Reconcile`. Routes: `POST /api/sessions/{id}/heartbeat`, `POST /api/sessions/{id}/reconcile`.

- [ ] **Step 1: Append sqlc queries**

```sql
-- name: UpdateCanonicalItemLiveState :one
UPDATE canonical_items SET stats_json = sqlc.arg(stats_json), quantity = sqlc.arg(quantity) WHERE id = sqlc.arg(id) RETURNING *;

-- name: UpdateCanonicalItemReconciled :one
UPDATE canonical_items
SET vault_state = sqlc.arg(vault_state), checked_out_to_game_id = NULL, checked_out_to_session_id = NULL
WHERE id = sqlc.arg(id)
RETURNING *;

-- name: UpdateCheckoutSessionHeartbeat :exec
UPDATE checkout_sessions SET last_heartbeat_at = CURRENT_TIMESTAMP WHERE id = ?;

-- name: UpdateCheckoutSessionReconciled :exec
UPDATE checkout_sessions SET status = 'Reconciled', ended_at = CURRENT_TIMESTAMP WHERE id = ?;
```

Run: `cd vault && sqlc generate`

- [ ] **Step 2: Write the failing tests**

Append to `sessions_test.go` (reuses the checkout flow from Task 8's `TestCreateSessionChecksOutItems` — copy its setup through session creation, then add):

```go
func TestHeartbeatUpdatesItemDurabilityAndSessionTimestamp(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	const insertItem = `INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, stats_json, origin_game, origin_item_id, tags_json, vault_state)
		VALUES ('item-1', ?, 'Weapon', 'Sword', 7, '{"durability":1.0}', 'minecraft', 'minecraft:diamond_sword', '[]', 'Stored')`
	sqlDB.Exec(insertItem, player.ID)
	cookie := seedSession(t, sessions, player.ID)

	createBody, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": []string{"item-1"}})
	createReq := httptest.NewRequest(http.MethodPost, "/api/sessions", bytes.NewReader(createBody))
	createReq.AddCookie(cookie)
	createRec := httptest.NewRecorder()
	router.ServeHTTP(createRec, createReq)
	var session struct{ ID string `json:"id"` }
	json.Unmarshal(createRec.Body.Bytes(), &session)

	heartbeatBody, _ := json.Marshal(map[string]any{
		"items": []map[string]any{{"itemId": "item-1", "durability": 0.5, "quantity": 1}},
	})
	hbReq := httptest.NewRequest(http.MethodPost, "/api/sessions/"+session.ID+"/heartbeat", bytes.NewReader(heartbeatBody))
	hbReq.AddCookie(cookie)
	hbRec := httptest.NewRecorder()
	router.ServeHTTP(hbRec, hbReq)
	if hbRec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", hbRec.Code, hbRec.Body.String())
	}

	item, err := queries.GetCanonicalItemByID(t.Context(), "item-1")
	if err != nil {
		t.Fatalf("GetCanonicalItemByID: %v", err)
	}
	if item.StatsJson != `{"durability":0.5}` {
		t.Errorf("expected updated durability in stats_json, got %q", item.StatsJson)
	}
	if item.VaultState != "CheckedOut" {
		t.Errorf("expected item to remain CheckedOut after heartbeat, got %q", item.VaultState)
	}
}

func TestReconcileReturnsItemsToStored(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	const insertItem = `INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, stats_json, quantity, origin_game, origin_item_id, tags_json, vault_state)
		VALUES ('item-1', ?, 'Material', 'Coal', 2, '{}', 10, 'minecraft', 'minecraft:coal', '[]', 'Stored')`
	sqlDB.Exec(insertItem, player.ID)
	cookie := seedSession(t, sessions, player.ID)

	createBody, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": []string{"item-1"}})
	createReq := httptest.NewRequest(http.MethodPost, "/api/sessions", bytes.NewReader(createBody))
	createReq.AddCookie(cookie)
	createRec := httptest.NewRecorder()
	router.ServeHTTP(createRec, createReq)
	var session struct{ ID string `json:"id"` }
	json.Unmarshal(createRec.Body.Bytes(), &session)

	reconcileBody, _ := json.Marshal(map[string]any{
		"items": []map[string]any{{"itemId": "item-1", "quantity": 6}},
	})
	reReq := httptest.NewRequest(http.MethodPost, "/api/sessions/"+session.ID+"/reconcile", bytes.NewReader(reconcileBody))
	reReq.AddCookie(cookie)
	reRec := httptest.NewRecorder()
	router.ServeHTTP(reRec, reReq)
	if reRec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", reRec.Code, reRec.Body.String())
	}

	item, err := queries.GetCanonicalItemByID(t.Context(), "item-1")
	if err != nil {
		t.Fatalf("GetCanonicalItemByID: %v", err)
	}
	if item.VaultState != "Stored" || item.Quantity != 6 {
		t.Errorf("expected Stored qty=6, got state=%q qty=%d", item.VaultState, item.Quantity)
	}

	sessionRow, err := queries.GetCheckoutSessionByID(t.Context(), session.ID)
	if err != nil {
		t.Fatalf("GetCheckoutSessionByID: %v", err)
	}
	if sessionRow.Status != "Reconciled" {
		t.Errorf("expected session status Reconciled, got %q", sessionRow.Status)
	}
}

func TestReconcileMarksZeroQuantityConsumed(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	const insertItem = `INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, stats_json, quantity, origin_game, origin_item_id, tags_json, vault_state)
		VALUES ('item-1', ?, 'Material', 'Coal', 2, '{}', 1, 'minecraft', 'minecraft:coal', '[]', 'Stored')`
	sqlDB.Exec(insertItem, player.ID)
	cookie := seedSession(t, sessions, player.ID)

	createBody, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": []string{"item-1"}})
	createReq := httptest.NewRequest(http.MethodPost, "/api/sessions", bytes.NewReader(createBody))
	createReq.AddCookie(cookie)
	createRec := httptest.NewRecorder()
	router.ServeHTTP(createRec, createReq)
	var session struct{ ID string `json:"id"` }
	json.Unmarshal(createRec.Body.Bytes(), &session)

	reconcileBody, _ := json.Marshal(map[string]any{
		"items": []map[string]any{{"itemId": "item-1", "quantity": 0}},
	})
	reReq := httptest.NewRequest(http.MethodPost, "/api/sessions/"+session.ID+"/reconcile", bytes.NewReader(reconcileBody))
	reReq.AddCookie(cookie)
	reRec := httptest.NewRecorder()
	router.ServeHTTP(reRec, reReq)

	item, err := queries.GetCanonicalItemByID(t.Context(), "item-1")
	if err != nil {
		t.Fatalf("GetCanonicalItemByID: %v", err)
	}
	if item.VaultState != "Consumed" {
		t.Errorf("expected Consumed for quantity 0, got %q", item.VaultState)
	}
}
```

- [ ] **Step 3: Run to verify failure**

Run: `cd vault && go test ./internal/api/... -run "TestHeartbeat|TestReconcile" -v`
Expected: FAIL

- [ ] **Step 4: Implement**

Append to `sessions.go`:

```go
type liveItemState struct {
	ItemID     string   `json:"itemId"`
	Durability *float64 `json:"durability,omitempty"`
	Quantity   *int64   `json:"quantity,omitempty"`
}

func (h *SessionsHandler) applyLiveState(r *http.Request, states []liveItemState) error {
	for _, state := range states {
		row, err := h.Queries.GetCanonicalItemByID(r.Context(), state.ItemID)
		if err != nil {
			return err
		}
		item, err := models.CanonicalItemFromDB(row)
		if err != nil {
			return err
		}
		if state.Durability != nil {
			item.Stats.Durability = state.Durability
		}
		quantity := item.Quantity
		if state.Quantity != nil {
			quantity = *state.Quantity
		}
		statsJSON, err := json.Marshal(item.Stats)
		if err != nil {
			return err
		}
		if _, err := h.Queries.UpdateCanonicalItemLiveState(r.Context(), db.UpdateCanonicalItemLiveStateParams{
			ID: state.ItemID, StatsJson: string(statsJSON), Quantity: quantity,
		}); err != nil {
			return err
		}
	}
	return nil
}

func (h *SessionsHandler) requireOwnedActiveSession(r *http.Request) (db.CheckoutSession, error) {
	sessionID := chi.URLParam(r, "id")
	playerID := h.Sessions.GetString(r.Context(), auth.SessionKeyPlayerID)
	session, err := h.Queries.GetCheckoutSessionByID(r.Context(), sessionID)
	if err != nil {
		return db.CheckoutSession{}, err
	}
	if session.PlayerID != playerID || session.Status != "Active" {
		return db.CheckoutSession{}, errors.New("not an active session owned by this player")
	}
	return session, nil
}

func (h *SessionsHandler) Heartbeat(w http.ResponseWriter, r *http.Request) {
	session, err := h.requireOwnedActiveSession(r)
	if err != nil {
		http.Error(w, "session not found or not active", http.StatusNotFound)
		return
	}
	var req struct {
		Items []liveItemState `json:"items"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	if err := h.applyLiveState(r, req.Items); err != nil {
		http.Error(w, "failed to apply item state", http.StatusInternalServerError)
		return
	}
	if err := h.Queries.UpdateCheckoutSessionHeartbeat(r.Context(), session.ID); err != nil {
		http.Error(w, "failed to record heartbeat", http.StatusInternalServerError)
		return
	}
	w.WriteHeader(http.StatusOK)
}

func (h *SessionsHandler) Reconcile(w http.ResponseWriter, r *http.Request) {
	session, err := h.requireOwnedActiveSession(r)
	if err != nil {
		http.Error(w, "session not found or not active", http.StatusNotFound)
		return
	}
	var req struct {
		Items []liveItemState `json:"items"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	if err := h.applyLiveState(r, req.Items); err != nil {
		http.Error(w, "failed to apply item state", http.StatusInternalServerError)
		return
	}
	for _, state := range req.Items {
		vaultState := "Stored"
		if state.Quantity != nil && *state.Quantity <= 0 {
			vaultState = "Consumed"
		}
		if _, err := h.Queries.UpdateCanonicalItemReconciled(r.Context(), db.UpdateCanonicalItemReconciledParams{
			ID: state.ItemID, VaultState: vaultState,
		}); err != nil {
			http.Error(w, "failed to reconcile item", http.StatusInternalServerError)
			return
		}
	}
	if err := h.Queries.UpdateCheckoutSessionReconciled(r.Context(), session.ID); err != nil {
		http.Error(w, "failed to close session", http.StatusInternalServerError)
		return
	}
	w.WriteHeader(http.StatusOK)
}
```

- [ ] **Step 5: Wire routes into `NewRouter`**

```go
r.Post("/sessions/{id}/heartbeat", sessionsHandler.Heartbeat)
r.Post("/sessions/{id}/reconcile", sessionsHandler.Reconcile)
```

- [ ] **Step 6: Run to verify pass**

Run: `cd vault && go test ./internal/api/... -v`
Expected: PASS

- [ ] **Step 7: Commit**

```bash
git add vault/db/queries.sql vault/internal/db vault/internal/api/sessions.go vault/internal/api/sessions_test.go vault/internal/api/router.go
git commit -m "feat(vault): add checkout heartbeat and reconcile"
```

**Suggested model:** most capable (same dupe-risk-adjacent reasoning as Task 8; heartbeat/reconcile is the anti-dupe backbone per Architecture).
**Human checkpoint:** none.

---

## Task 10: Abandon-session timeout sweep

**Files:**
- Modify: `vault/db/queries.sql` (append)
- Create: `vault/internal/reconcile/abandon.go`
- Test: `vault/internal/reconcile/abandon_test.go`
- Modify: `vault/cmd/vault/main.go`

**Interfaces:**
- Produces: `func SweepAbandonedSessions(ctx context.Context, q *db.Queries, timeout time.Duration) (int, error)` (returns count flipped, for logging) and `func StartAbandonSweeper(ctx context.Context, q *db.Queries, interval, timeout time.Duration)` (blocking goroutine loop — `main.go` calls this in a `go` statement).

- [ ] **Step 1: Append sqlc queries**

```sql
-- name: ListStaleActiveSessions :many
SELECT * FROM checkout_sessions
WHERE status = 'Active' AND ended_at IS NULL
  AND (last_heartbeat_at IS NULL OR last_heartbeat_at < sqlc.arg(cutoff))
  AND started_at < sqlc.arg(cutoff);

-- name: MarkCheckoutSessionAbandoned :exec
UPDATE checkout_sessions SET status = 'Abandoned' WHERE id = ?;

-- name: MarkCanonicalItemLocked :exec
UPDATE canonical_items SET vault_state = 'Locked' WHERE id = ?;
```

(The `started_at < cutoff` clause matters: a session with no heartbeat yet because it was created seconds ago must not be swept just for lacking a `last_heartbeat_at`.)

Run: `cd vault && sqlc generate`

- [ ] **Step 2: Write the failing tests**

```go
package reconcile

import (
	"database/sql"
	"encoding/json"
	"path/filepath"
	"testing"
	"time"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

func newTestQueries(t *testing.T) (*db.Queries, *sql.DB) {
	t.Helper()
	sqlDB, err := sql.Open("sqlite", filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	t.Cleanup(func() { sqlDB.Close() })
	if err := migrations.Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}
	return db.New(sqlDB), sqlDB
}

func TestSweepFlipsStaleSessionAndLocksItems(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	player, err := q.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	itemIDs, _ := json.Marshal([]string{"item-1"})
	staleTime := time.Now().Add(-10 * time.Minute)
	if _, err := sqlDB.Exec(
		`INSERT INTO checkout_sessions (id, player_id, game_id, item_ids_json, started_at, last_heartbeat_at, status) VALUES (?, ?, 'minecraft', ?, ?, ?, 'Active')`,
		"session-1", player.ID, string(itemIDs), staleTime, staleTime,
	); err != nil {
		t.Fatalf("seeding stale session: %v", err)
	}
	if _, err := sqlDB.Exec(
		`INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, stats_json, origin_game, origin_item_id, tags_json, vault_state, checked_out_to_session_id) VALUES ('item-1', ?, 'Weapon', 'Sword', 7, '{}', 'minecraft', 'minecraft:diamond_sword', '[]', 'CheckedOut', 'session-1')`,
		player.ID,
	); err != nil {
		t.Fatalf("seeding checked-out item: %v", err)
	}

	count, err := SweepAbandonedSessions(t.Context(), q, 5*time.Minute)
	if err != nil {
		t.Fatalf("SweepAbandonedSessions: %v", err)
	}
	if count != 1 {
		t.Errorf("expected 1 session swept, got %d", count)
	}

	session, err := q.GetCheckoutSessionByID(t.Context(), "session-1")
	if err != nil {
		t.Fatalf("GetCheckoutSessionByID: %v", err)
	}
	if session.Status != "Abandoned" {
		t.Errorf("expected Abandoned, got %q", session.Status)
	}
	item, err := q.GetCanonicalItemByID(t.Context(), "item-1")
	if err != nil {
		t.Fatalf("GetCanonicalItemByID: %v", err)
	}
	if item.VaultState != "Locked" {
		t.Errorf("expected Locked, got %q", item.VaultState)
	}
}

func TestSweepIgnoresRecentSessionWithNoHeartbeatYet(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	player, err := q.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	itemIDs, _ := json.Marshal([]string{"item-1"})
	if _, err := sqlDB.Exec(
		`INSERT INTO checkout_sessions (id, player_id, game_id, item_ids_json, status) VALUES (?, ?, 'minecraft', ?, 'Active')`,
		"session-1", player.ID, string(itemIDs),
	); err != nil {
		t.Fatalf("seeding fresh session: %v", err)
	}

	count, err := SweepAbandonedSessions(t.Context(), q, 5*time.Minute)
	if err != nil {
		t.Fatalf("SweepAbandonedSessions: %v", err)
	}
	if count != 0 {
		t.Errorf("expected 0 sessions swept (too recent), got %d", count)
	}
}
```

- [ ] **Step 3: Run to verify failure**

Run: `cd vault && go test ./internal/reconcile/... -v`
Expected: FAIL (package doesn't exist)

- [ ] **Step 4: Implement**

```go
package reconcile

import (
	"context"
	"encoding/json"
	"log"
	"time"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// SweepAbandonedSessions flips any 'Active' checkout session whose
// last_heartbeat_at (or, if it never got one, started_at) is older than
// timeout to 'Abandoned', locking its items so they're excluded from any
// new checkout until a manual reconciliation step runs — see Architecture
// §4's crash/abandon case and the spec's stated Phase 1 scope cut (no admin
// unlock tooling yet; a Locked item is fixed via direct DB access).
func SweepAbandonedSessions(ctx context.Context, q *db.Queries, timeout time.Duration) (int, error) {
	cutoff := time.Now().Add(-timeout)
	stale, err := q.ListStaleActiveSessions(ctx, cutoff)
	if err != nil {
		return 0, err
	}
	for _, session := range stale {
		var itemIDs []string
		if err := json.Unmarshal([]byte(session.ItemIdsJson), &itemIDs); err != nil {
			return 0, err
		}
		for _, itemID := range itemIDs {
			if err := q.MarkCanonicalItemLocked(ctx, itemID); err != nil {
				return 0, err
			}
		}
		if err := q.MarkCheckoutSessionAbandoned(ctx, session.ID); err != nil {
			return 0, err
		}
	}
	return len(stale), nil
}

// StartAbandonSweeper runs SweepAbandonedSessions on a fixed interval until
// ctx is cancelled. Intended to be launched with `go StartAbandonSweeper(...)`
// from main.go — it never returns on its own.
func StartAbandonSweeper(ctx context.Context, q *db.Queries, interval, timeout time.Duration) {
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			count, err := SweepAbandonedSessions(ctx, q, timeout)
			if err != nil {
				log.Printf("abandon sweep failed: %v", err)
				continue
			}
			if count > 0 {
				log.Printf("abandon sweep: flipped %d stale session(s) to Abandoned", count)
			}
		}
	}
}
```

- [ ] **Step 5: Wire into `main.go`**

Add after the router/adminRouter setup, before the `errCh` goroutines:

```go
sweepCtx, cancelSweep := context.WithCancel(context.Background())
defer cancelSweep()
go reconcile.StartAbandonSweeper(sweepCtx, queries, 60*time.Second, 5*time.Minute)
```

Add `"context"` and `"github.com/nate-griff/MMO-CPG/vault/internal/reconcile"` to `main.go`'s imports.

- [ ] **Step 6: Run to verify pass**

Run: `cd vault && go test ./... -v`
Expected: PASS (all packages, including a `go build ./...` sanity check for `main.go`'s new wiring — run `cd vault && go build ./...` too)

- [ ] **Step 7: Commit**

```bash
git add vault/db/queries.sql vault/internal/db vault/internal/reconcile vault/cmd/vault/main.go
git commit -m "feat(vault): add abandon-session timeout sweep"
```

**Suggested model:** most capable (concurrency + the crash/dupe-prevention logic is the highest-consequence code in this plan if it's wrong — flag for extra reviewer scrutiny).
**Human checkpoint:** none.

---

## Task 11: Resource shop buy/sell

**Files:**
- Modify: `vault/db/queries.sql` (append)
- Create: `vault/internal/api/shop.go`
- Test: `vault/internal/api/shop_test.go`
- Modify: `vault/internal/api/router.go`

**Interfaces:**
- Consumes: `db.Queries` shop/wallet queries, `economy.HasCapacity`.
- Produces: `ShopHandler` with `List`, `Buy`, `Sell`. Routes: `GET /api/shop/{gameId}`, `POST /api/shop/{gameId}/buy`, `POST /api/shop/{gameId}/sell`.

- [ ] **Step 1: Append sqlc queries**

```sql
-- name: GetStoredItemByOwnerAndSubcategory :one
SELECT * FROM canonical_items
WHERE owner_id = ? AND subcategory = ? AND vault_state = 'Stored'
ORDER BY created_at LIMIT 1;

-- name: UpdateCanonicalItemQuantity :one
UPDATE canonical_items SET quantity = sqlc.arg(quantity) WHERE id = sqlc.arg(id) RETURNING *;

-- name: DeleteCanonicalItem :exec
DELETE FROM canonical_items WHERE id = ?;

-- name: CreditWallet :one
UPDATE wallets SET balance = balance + sqlc.arg(amount), updated_at = CURRENT_TIMESTAMP WHERE player_id = sqlc.arg(player_id) RETURNING *;
```

(`CreditWallet` is the sell-side counterpart to the existing `DebitWallet` in `wallet.go` — same shape, opposite sign, both needed since `Buy` debits and `Sell` credits.)

Run: `cd vault && sqlc generate`

- [ ] **Step 2: Write the failing tests**

```go
package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

func TestShopListReturnsSeededListings(t *testing.T) {
	router, _, _, _ := newTestRouter(t)
	req := httptest.NewRequest(http.MethodGet, "/api/shop/minecraft", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got []struct {
		Subcategory string `json:"subcategory"`
	}
	json.Unmarshal(rec.Body.Bytes(), &got)
	if len(got) == 0 {
		t.Fatal("expected seeded shop listings, got none")
	}
}

func TestSellRequiresStoredItemAndCreditsWallet(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	const insertItem = `INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, stats_json, quantity, origin_game, origin_item_id, tags_json, vault_state)
		VALUES ('item-1', ?, 'Material', 'Coal', 2, '{}', 10, 'minecraft', 'minecraft:coal', '[]', 'Stored')`
	sqlDB.Exec(insertItem, player.ID)
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{"subcategory": "Coal", "quantity": 4})
	req := httptest.NewRequest(http.MethodPost, "/api/shop/minecraft/sell", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	wallet, err := queries.GetWalletByPlayerID(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("GetWalletByPlayerID: %v", err)
	}
	if wallet.Balance != 12 { // Coal sell_price 3 (Task 1 seed) * 4
		t.Errorf("expected balance 12, got %d", wallet.Balance)
	}
	item, err := queries.GetCanonicalItemByID(t.Context(), "item-1")
	if err != nil {
		t.Fatalf("GetCanonicalItemByID: %v", err)
	}
	if item.Quantity != 6 {
		t.Errorf("expected remaining quantity 6, got %d", item.Quantity)
	}
}

func TestBuyDebitsWalletAndMintsItem(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	sqlDB.Exec(`UPDATE wallets SET balance = 100 WHERE player_id = ?`, player.ID)
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{"subcategory": "Coal", "quantity": 5})
	req := httptest.NewRequest(http.MethodPost, "/api/shop/minecraft/buy", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	wallet, err := queries.GetWalletByPlayerID(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("GetWalletByPlayerID: %v", err)
	}
	if wallet.Balance != 65 { // 100 - (Coal buy_price 7 * 5)
		t.Errorf("expected balance 65, got %d", wallet.Balance)
	}

	items, err := queries.ListItemsByOwner(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("ListItemsByOwner: %v", err)
	}
	if len(items) != 1 || items[0].Subcategory != "Coal" || items[0].Quantity != 5 {
		t.Fatalf("expected 1 Coal item qty 5, got %+v", items)
	}
}
```

- [ ] **Step 3: Run to verify failure**

Run: `cd vault && go test ./internal/api/... -run "TestShop|TestSell|TestBuy" -v`
Expected: FAIL

- [ ] **Step 4: Implement**

```go
package api

import (
	"database/sql"
	"encoding/json"
	"net/http"

	"github.com/alexedwards/scs/v2"
	"github.com/go-chi/chi/v5"
	"github.com/google/uuid"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/economy"
)

type ShopHandler struct {
	Sessions *scs.SessionManager
	Queries  *db.Queries
	DB       *sql.DB
}

type shopListingResponse struct {
	Category    string `json:"category"`
	Subcategory string `json:"subcategory"`
	SellPrice   int64  `json:"sellPrice"`
	BuyPrice    int64  `json:"buyPrice"`
}

func (h *ShopHandler) List(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	rows, err := h.Queries.ListShopListings(r.Context(), gameID)
	if err != nil {
		http.Error(w, "failed to load shop", http.StatusInternalServerError)
		return
	}
	resp := make([]shopListingResponse, 0, len(rows))
	for _, row := range rows {
		resp = append(resp, shopListingResponse{Category: row.Category, Subcategory: row.Subcategory, SellPrice: row.SellPrice, BuyPrice: row.BuyPrice})
	}
	writeJSON(w, resp)
}

func (h *ShopHandler) Sell(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	playerID := h.Sessions.GetString(r.Context(), auth.SessionKeyPlayerID)
	var req struct {
		Subcategory string `json:"subcategory"`
		Quantity    int64  `json:"quantity"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Quantity < 1 {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}

	tx, err := h.DB.BeginTx(r.Context(), nil)
	if err != nil {
		http.Error(w, "failed to start transaction", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)

	listing, err := txQueries.GetShopListingBySubcategory(r.Context(), db.GetShopListingBySubcategoryParams{GameID: gameID, Subcategory: req.Subcategory})
	if err != nil {
		http.Error(w, "item not sellable", http.StatusBadRequest)
		return
	}
	item, err := txQueries.GetStoredItemByOwnerAndSubcategory(r.Context(), db.GetStoredItemByOwnerAndSubcategoryParams{OwnerID: playerID, Subcategory: req.Subcategory})
	if err != nil || item.Quantity < req.Quantity {
		http.Error(w, "insufficient quantity in vault", http.StatusBadRequest)
		return
	}

	remaining := item.Quantity - req.Quantity
	if remaining > 0 {
		if _, err := txQueries.UpdateCanonicalItemQuantity(r.Context(), db.UpdateCanonicalItemQuantityParams{ID: item.ID, Quantity: remaining}); err != nil {
			http.Error(w, "failed to update item quantity", http.StatusInternalServerError)
			return
		}
	} else {
		if err := txQueries.DeleteCanonicalItem(r.Context(), item.ID); err != nil {
			http.Error(w, "failed to remove sold item", http.StatusInternalServerError)
			return
		}
	}

	payout := listing.SellPrice * req.Quantity
	newWallet, err := txQueries.CreditWallet(r.Context(), db.CreditWalletParams{Amount: payout, PlayerID: playerID})
	if err != nil {
		http.Error(w, "failed to credit wallet", http.StatusInternalServerError)
		return
	}
	if _, err := txQueries.CreateWalletTransaction(r.Context(), db.CreateWalletTransactionParams{
		ID: uuid.NewString(), PlayerID: playerID, Amount: payout, BalanceAfter: newWallet.Balance, Reason: "shop_sell",
	}); err != nil {
		http.Error(w, "failed to record transaction", http.StatusInternalServerError)
		return
	}
	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to commit sale", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]int64{"balance": newWallet.Balance})
}

func (h *ShopHandler) Buy(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	playerID := h.Sessions.GetString(r.Context(), auth.SessionKeyPlayerID)
	var req struct {
		Subcategory string `json:"subcategory"`
		Quantity    int64  `json:"quantity"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Quantity < 1 {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}

	tx, err := h.DB.BeginTx(r.Context(), nil)
	if err != nil {
		http.Error(w, "failed to start transaction", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)

	listing, err := txQueries.GetShopListingBySubcategory(r.Context(), db.GetShopListingBySubcategoryParams{GameID: gameID, Subcategory: req.Subcategory})
	if err != nil {
		http.Error(w, "item not buyable", http.StatusBadRequest)
		return
	}
	cost := listing.BuyPrice * req.Quantity
	wallet, err := txQueries.GetWalletByPlayerID(r.Context(), playerID)
	if err != nil {
		http.Error(w, "failed to load wallet", http.StatusInternalServerError)
		return
	}
	if wallet.Balance < cost {
		http.Error(w, "insufficient balance", http.StatusBadRequest)
		return
	}
	used, err := txQueries.CountStoredItemsByOwner(r.Context(), playerID)
	if err != nil {
		http.Error(w, "failed to check capacity", http.StatusInternalServerError)
		return
	}
	cap, err := txQueries.GetVaultCapacityByPlayerID(r.Context(), playerID)
	if err != nil {
		http.Error(w, "failed to load capacity", http.StatusInternalServerError)
		return
	}
	if !economy.HasCapacity(used, cap.Slots) {
		http.Error(w, "vault full", http.StatusBadRequest)
		return
	}

	newWallet, err := txQueries.DebitWallet(r.Context(), db.DebitWalletParams{Amount: cost, PlayerID: playerID})
	if err != nil {
		http.Error(w, "failed to debit wallet", http.StatusInternalServerError)
		return
	}
	if _, err := txQueries.CreateWalletTransaction(r.Context(), db.CreateWalletTransactionParams{
		ID: uuid.NewString(), PlayerID: playerID, Amount: -cost, BalanceAfter: newWallet.Balance, Reason: "shop_buy",
	}); err != nil {
		http.Error(w, "failed to record transaction", http.StatusInternalServerError)
		return
	}
	if _, err := txQueries.CreateCanonicalItem(r.Context(), db.CreateCanonicalItemParams{
		ID: uuid.NewString(), OwnerID: playerID, Category: listing.Category, Subcategory: listing.Subcategory,
		Tier: 1, StatsJson: "{}", Quantity: req.Quantity, OriginGame: gameID, OriginItemID: "shop:" + req.Subcategory, TagsJson: "[]",
	}); err != nil {
		http.Error(w, "failed to mint purchased item", http.StatusInternalServerError)
		return
	}
	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to commit purchase", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]int64{"balance": newWallet.Balance})
}
```

Note on `Buy`'s minted item: `Tier: 1` and `OriginItemID: "shop:" + req.Subcategory` are placeholders distinct from a real import — a shop-bought resource has no native durability/enchantment data to derive a tier from, and its origin is the shop, not a native item ID a catalog reverse-lookup would resolve. This means a shop-bought item claimed back into Minecraft needs `catalog.ReverseLookup` to succeed on `(category, subcategory, material)` alone (material is empty here, matching the seeded materials' NULL-material rows from Task 1) — confirm this resolves correctly by re-running Task 8's claim test pattern against a shop-bought item as part of this task's review, not just the two tests above.

- [ ] **Step 5: Wire routes into `NewRouter`**

```go
shopHandler := &ShopHandler{Sessions: deps.Sessions, Queries: deps.Queries, DB: deps.DB}
r.Get("/shop/{gameId}", shopHandler.List)
r.Post("/shop/{gameId}/buy", shopHandler.Buy)
r.Post("/shop/{gameId}/sell", shopHandler.Sell)
```

- [ ] **Step 6: Run to verify pass**

Run: `cd vault && go test ./internal/api/... -v`
Expected: PASS

- [ ] **Step 7: Commit**

```bash
git add vault/db/queries.sql vault/internal/db vault/internal/api/shop.go vault/internal/api/shop_test.go vault/internal/api/router.go
git commit -m "feat(vault): add resource shop buy/sell endpoints"
```

**Suggested model:** standard (transactional, but follows `wallet.go`'s established pattern closely).
**Human checkpoint:** none.

---

## Task 12: Admin shop CRUD

**Files:**
- Create: `vault/internal/api/adminshop.go`
- Test: `vault/internal/api/adminshop_test.go`
- Modify: `vault/internal/api/router.go` (admin router)

**Interfaces:**
- Same shape as Task 6's `AdminCatalogHandler` — reuse `newAdminTestRouter` from that task's tests.

- [ ] **Step 1: Write the failing tests**

Same two-test pattern as Task 6 (`TestAdminCatalogListReturnsSeededMappings` / `TestAdminCatalogReplaceOverwritesRows`), targeted at shop listings instead:

```go
package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestAdminShopListReturnsSeededListings(t *testing.T) {
	router := newAdminTestRouter(t, map[string]struct{}{"discord-admin": {}})
	req := httptest.NewRequest(http.MethodGet, "/admin/shop/minecraft", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got []struct{ Subcategory string `json:"subcategory"` }
	json.Unmarshal(rec.Body.Bytes(), &got)
	if len(got) == 0 {
		t.Fatal("expected seeded listings, got none")
	}
}

func TestAdminShopReplaceOverwritesRows(t *testing.T) {
	router := newAdminTestRouter(t, map[string]struct{}{"discord-admin": {}})
	body, _ := json.Marshal([]map[string]any{
		{"category": "Material", "subcategory": "Custom", "sellPrice": 1, "buyPrice": 2},
	})
	req := httptest.NewRequest(http.MethodPut, "/admin/shop/minecraft", bytes.NewReader(body))
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	listRec := httptest.NewRecorder()
	router.ServeHTTP(listRec, httptest.NewRequest(http.MethodGet, "/admin/shop/minecraft", nil))
	var got []struct{ Subcategory string `json:"subcategory"` }
	json.Unmarshal(listRec.Body.Bytes(), &got)
	if len(got) != 1 || got[0].Subcategory != "Custom" {
		t.Fatalf("expected replace to fully overwrite rows, got %+v", got)
	}
}
```

Remember (per Task 6 Step 2's note): these need an admin session cookie attached, seeded the same way `admin_test.go`'s existing tests do — attach it in both requests above before implementing.

- [ ] **Step 2: Run to verify failure**

Run: `cd vault && go test ./internal/api/... -run TestAdminShop -v`
Expected: FAIL

- [ ] **Step 3: Implement**

```go
package api

import (
	"encoding/json"
	"net/http"

	"github.com/go-chi/chi/v5"
	"github.com/google/uuid"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

type AdminShopHandler struct {
	Queries *db.Queries
}

func (h *AdminShopHandler) List(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	rows, err := h.Queries.ListShopListings(r.Context(), gameID)
	if err != nil {
		http.Error(w, "failed to load shop", http.StatusInternalServerError)
		return
	}
	resp := make([]shopListingResponse, 0, len(rows))
	for _, row := range rows {
		resp = append(resp, shopListingResponse{Category: row.Category, Subcategory: row.Subcategory, SellPrice: row.SellPrice, BuyPrice: row.BuyPrice})
	}
	writeJSON(w, resp)
}

func (h *AdminShopHandler) Replace(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	var req []shopListingResponse
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	if err := h.Queries.DeleteShopListings(r.Context(), gameID); err != nil {
		http.Error(w, "failed to clear existing shop", http.StatusInternalServerError)
		return
	}
	for _, listing := range req {
		if listing.BuyPrice <= listing.SellPrice {
			http.Error(w, "buyPrice must exceed sellPrice for every listing", http.StatusBadRequest)
			return
		}
		if _, err := h.Queries.CreateShopListing(r.Context(), db.CreateShopListingParams{
			ID: uuid.NewString(), GameID: gameID, Category: listing.Category, Subcategory: listing.Subcategory,
			SellPrice: listing.SellPrice, BuyPrice: listing.BuyPrice,
		}); err != nil {
			http.Error(w, "failed to write shop listing", http.StatusInternalServerError)
			return
		}
	}
	w.WriteHeader(http.StatusOK)
}
```

`shopListingResponse` is already defined in `shop.go` (Task 11) — reused here rather than redefined, since both handlers describe the same wire shape.

- [ ] **Step 4: Wire routes into `NewAdminRouter`**

```go
adminShopHandler := &AdminShopHandler{Queries: deps.Queries}
r.Get("/admin/shop/{gameId}", adminShopHandler.List)
r.Put("/admin/shop/{gameId}", adminShopHandler.Replace)
```

- [ ] **Step 5: Run to verify pass**

Run: `cd vault && go test ./internal/api/... -v`
Expected: PASS

- [ ] **Step 6: Commit**

```bash
git add vault/internal/api/adminshop.go vault/internal/api/adminshop_test.go vault/internal/api/router.go
git commit -m "feat(vault): add admin CRUD for the resource shop"
```

**Suggested model:** cheap/haiku (closely mirrors Task 6's already-reviewed pattern — but validate the `buyPrice > sellPrice` check made it in, since Task 6's version had no price-relationship invariant to enforce).
**Human checkpoint:** none.

---

## Task 13: Full HTTP contract test

**Files:**
- Create: `vault/internal/api/phase1contract_test.go`

**Interfaces:**
- Consumes: every route from Tasks 3-4, 7-9, 11. No new production code — this is the automated stand-in for "play the mod" the spec's Local Dev & Testing section calls for.

- [ ] **Step 1: Write the end-to-end test**

```go
package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// TestPhase1FullContract walks the entire mod-facing flow the spec
// describes — link, import, checkout, claim, heartbeat, reconcile, shop —
// against a real router with no Minecraft client involved. This is the
// automated coverage the spec's Local Dev & Testing section calls for in
// place of the mod's own (unautomatable-here) manual test passes.
func TestPhase1FullContract(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	if _, err := queries.CreateWallet(t.Context(), player.ID); err != nil {
		t.Fatalf("CreateWallet: %v", err)
	}
	if _, err := queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25}); err != nil {
		t.Fatalf("CreateVaultCapacity: %v", err)
	}
	dashboardCookie := seedSession(t, sessions, player.ID)

	// 1. Link: mod starts a code, dashboard confirms it, mod polls for a token.
	startRec := httptest.NewRecorder()
	router.ServeHTTP(startRec, httptest.NewRequest(http.MethodPost, "/api/adapter/link/start", nil))
	var link struct{ Code string `json:"code"` }
	json.Unmarshal(startRec.Body.Bytes(), &link)

	confirmBody, _ := json.Marshal(map[string]string{"code": link.Code})
	confirmReq := httptest.NewRequest(http.MethodPost, "/api/players/me/link-device", bytes.NewReader(confirmBody))
	confirmReq.AddCookie(dashboardCookie)
	router.ServeHTTP(httptest.NewRecorder(), confirmReq)

	pollRec := httptest.NewRecorder()
	router.ServeHTTP(pollRec, httptest.NewRequest(http.MethodGet, "/api/adapter/link/poll?code="+link.Code, nil))
	var claimed struct{ Token string `json:"token"` }
	json.Unmarshal(pollRec.Body.Bytes(), &claimed)
	if claimed.Token == "" {
		t.Fatalf("expected a token from poll, got %s", pollRec.Body.String())
	}
	authHeader := "Bearer " + claimed.Token

	doAuthed := func(method, path string, body []byte) *httptest.ResponseRecorder {
		var reader *bytes.Reader
		if body != nil {
			reader = bytes.NewReader(body)
		} else {
			reader = bytes.NewReader(nil)
		}
		req := httptest.NewRequest(method, path, reader)
		req.Header.Set("Authorization", authHeader)
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, req)
		return rec
	}

	// 2. Import a diamond sword using the mod's bearer token, not a cookie.
	importBody, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items": []map[string]any{
			{"nativeItemId": "minecraft:diamond_sword", "quantity": 1, "currentDurability": 1561, "maxDurability": 1561},
		},
	})
	importRec := doAuthed(http.MethodPost, "/api/players/me/items/import", importBody)
	if importRec.Code != http.StatusOK {
		t.Fatalf("import: expected 200, got %d: %s", importRec.Code, importRec.Body.String())
	}
	var imported struct {
		Imported []struct{ ID string `json:"id"` } `json:"imported"`
	}
	json.Unmarshal(importRec.Body.Bytes(), &imported)
	if len(imported.Imported) != 1 {
		t.Fatalf("expected 1 imported item, got %+v", imported)
	}
	itemID := imported.Imported[0].ID

	// 3. Checkout: create a session for the imported item.
	sessionBody, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": []string{itemID}})
	sessionRec := doAuthed(http.MethodPost, "/api/sessions", sessionBody)
	if sessionRec.Code != http.StatusOK {
		t.Fatalf("create session: expected 200, got %d: %s", sessionRec.Code, sessionRec.Body.String())
	}
	var session struct{ ID string `json:"id"` }
	json.Unmarshal(sessionRec.Body.Bytes(), &session)

	// 4. Claim: mod fetches the active session and resolves the native item.
	claimRec := doAuthed(http.MethodGet, "/api/sessions/"+session.ID, nil)
	if claimRec.Code != http.StatusOK {
		t.Fatalf("claim: expected 200, got %d: %s", claimRec.Code, claimRec.Body.String())
	}
	var claimedSession struct {
		Items []struct{ NativeItemID string `json:"nativeItemId"` } `json:"items"`
	}
	json.Unmarshal(claimRec.Body.Bytes(), &claimedSession)
	if len(claimedSession.Items) != 1 || claimedSession.Items[0].NativeItemID != "minecraft:diamond_sword" {
		t.Fatalf("expected claim to resolve minecraft:diamond_sword, got %+v", claimedSession.Items)
	}

	// 5. Heartbeat: report durability drop.
	heartbeatBody, _ := json.Marshal(map[string]any{
		"items": []map[string]any{{"itemId": itemID, "durability": 0.9}},
	})
	heartbeatRec := doAuthed(http.MethodPost, "/api/sessions/"+session.ID+"/heartbeat", heartbeatBody)
	if heartbeatRec.Code != http.StatusOK {
		t.Fatalf("heartbeat: expected 200, got %d: %s", heartbeatRec.Code, heartbeatRec.Body.String())
	}

	// 6. Reconcile: logout, return item to Stored.
	reconcileBody, _ := json.Marshal(map[string]any{
		"items": []map[string]any{{"itemId": itemID, "durability": 0.85, "quantity": 1}},
	})
	reconcileRec := doAuthed(http.MethodPost, "/api/sessions/"+session.ID+"/reconcile", reconcileBody)
	if reconcileRec.Code != http.StatusOK {
		t.Fatalf("reconcile: expected 200, got %d: %s", reconcileRec.Code, reconcileRec.Body.String())
	}
	item, err := queries.GetCanonicalItemByID(t.Context(), itemID)
	if err != nil {
		t.Fatalf("GetCanonicalItemByID: %v", err)
	}
	if item.VaultState != "Stored" {
		t.Errorf("expected item Stored after reconcile, got %q", item.VaultState)
	}

	// 7. Shop: import + sell a stack of coal for coins (the spec's actual
	// "done when" scenario), using the same adapter token throughout.
	coalImportBody, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items":  []map[string]any{{"nativeItemId": "minecraft:coal", "quantity": 20}},
	})
	doAuthed(http.MethodPost, "/api/players/me/items/import", coalImportBody)

	sellBody, _ := json.Marshal(map[string]any{"subcategory": "Coal", "quantity": 20})
	sellRec := doAuthed(http.MethodPost, "/api/shop/minecraft/sell", sellBody)
	if sellRec.Code != http.StatusOK {
		t.Fatalf("sell: expected 200, got %d: %s", sellRec.Code, sellRec.Body.String())
	}
	var sellResult struct{ Balance int64 `json:"balance"` }
	json.Unmarshal(sellRec.Body.Bytes(), &sellResult)
	if sellResult.Balance != 60 { // Coal sell_price 3 * 20 (Task 1 seed data)
		t.Errorf("expected balance 60 after selling 20 coal, got %d", sellResult.Balance)
	}
}
```

- [ ] **Step 2: Run to verify pass**

Run: `cd vault && go test ./internal/api/... -run TestPhase1FullContract -v`
Expected: PASS. If any step fails, that's a genuine integration bug between two tasks' handlers — fix the handler, not the test, unless the test itself has a mismatched assumption (check against the spec's stated seed values first).

- [ ] **Step 3: Run the full suite one more time**

Run: `cd vault && go test ./... -v && go vet ./... && go build ./...`
Expected: everything PASS/clean — this is the last vault-side task, a good point to confirm nothing upstream regressed.

- [ ] **Step 4: Commit**

```bash
git add vault/internal/api/phase1contract_test.go
git commit -m "test(vault): add full Phase 1 HTTP contract test (link through shop)"
```

**Suggested model:** standard (integration test spanning every prior task's interfaces — needs to actually understand the whole flow, not just one file).
**Human checkpoint:** none. This task is also a natural point to pause and let your human partner know the entire vault-side API surface is done and automatically verified, before starting the Fabric mod.

---

## Task 14: Fabric mod Gradle scaffold

**Files:**
- Create: `adapters/minecraft/settings.gradle`, `adapters/minecraft/build.gradle`, `adapters/minecraft/gradle.properties`
- Create: `adapters/minecraft/src/main/resources/fabric.mod.json`
- Create: `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/MmoCpgMod.java`
- Create: `adapters/minecraft/src/main/resources/mmocpg.mixins.json` (empty shell — no mixins needed yet, but Loom expects the file referenced from `fabric.mod.json` to exist)

**Interfaces:**
- Produces: a buildable, runnable Fabric mod skeleton. `MmoCpgMod.onInitialize()` is the entrypoint every later mod task hangs its own initialization off of.

- [ ] **Step 1: "Verify before implementing" — generate the real scaffold, don't hand-copy this plan's files verbatim**

Minecraft 26.1+ ships as unobfuscated Java — real class/method/field names baked directly into the game jar — which is what Yarn mappings used to exist to provide. That's a significant, recent toolchain change (per project-owner correction; not something in this plan's training-data knowledge), and it changes what Loom's `dependencies` block needs: no `mappings` line at all, since there's no obfuscation to translate. **Before writing any file below, go to `https://fabricmc.net/develop/`, select Minecraft 26.2, and generate a real scaffold.** Use its `build.gradle`/`gradle.properties`/`settings.gradle` as the actual source of truth — the versions below (Loom plugin version, exact dependency block shape) are this plan's best-effort placeholders, current knowledge of Fabric Loader `0.19.3` and Fabric API `0.156.0+26.2` (both confirmed live against Fabric's own APIs on 2026-08-03) is solid, but the *mappings-free dependency block syntax itself* is not — the generator will have it right since Fabric's own tooling has to already support whatever 26.1 changed. Treat this task's files as a structural checklist (what files need to exist, what the entrypoint class needs to do) rather than a literal copy source for the Gradle files specifically.

- [ ] **Step 2: `settings.gradle`**

```gradle
pluginManagement {
    repositories {
        maven { url = "https://maven.fabricmc.net/" }
        gradlePluginPortal()
    }
}
```

- [ ] **Step 3: `gradle.properties`**

```properties
minecraft_version=26.2
loader_version=0.19.3

mod_version=0.1.0
maven_group=dev.nategriff
archives_base_name=mmo-cpg-minecraft

fabric_version=0.156.0+26.2
```

No `yarn_mappings` property — intentional, per Step 1. If the generated scaffold from Step 1 uses a differently-named property for something mappings-adjacent (e.g. a flag selecting "no mappings" mode explicitly), adopt its naming instead of inventing one here.

- [ ] **Step 4: `build.gradle`**

```gradle
plugins {
    id 'fabric-loom' version '1.9-SNAPSHOT'
    id 'maven-publish'
}

version = project.mod_version
group = project.maven_group

repositories {
    maven { url = "https://maven.fabricmc.net/" }
}

dependencies {
    minecraft "com.mojang:minecraft:${project.minecraft_version}"
    // No `mappings` line — 26.2 ships unobfuscated, so there is nothing for
    // Loom to remap. Confirm this is actually all Loom needs (vs. requiring
    // some explicit "skip mappings" call) against Step 1's generated scaffold
    // before trusting this dependency block as complete.
    modImplementation "net.fabricmc:fabric-loader:${project.loader_version}"
    modImplementation "net.fabricmc.fabric-api:fabric-api:${project.fabric_version}"
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

processResources {
    inputs.property "version", project.version
    filesMatching("fabric.mod.json") {
        expand "version": project.version
    }
}
```

(`fabric-loom` version `1.9-SNAPSHOT` is a placeholder, same caveat as Step 1 — use whatever the generator produces. A Loom version old enough to predate 26.1's unobfuscation change may not support building against 26.2 at all; the generator selecting 26.2 as an option is itself the signal that the Loom version it pairs with does support it.)

- [ ] **Step 5: `src/main/resources/fabric.mod.json`**

```json
{
  "schemaVersion": 1,
  "id": "mmocpg",
  "version": "${version}",
  "name": "MMO CPG Vault",
  "description": "Push and pull items between Minecraft and your MMO CPG vault.",
  "authors": ["nate-griff"],
  "license": "GPL-3.0",
  "environment": "client",
  "entrypoints": {
    "client": ["dev.nategriff.mmocpg.MmoCpgMod"]
  },
  "mixins": ["mmocpg.mixins.json"],
  "depends": {
    "fabricloader": ">=0.19.3",
    "minecraft": "~26.2",
    "java": ">=21",
    "fabric-api": "*"
  }
}
```

`"environment": "client"` matters — this is a client-embedded adapter per the spec's Scope section, never loaded on a dedicated server, unlike Phase 1.5's future mod.

- [ ] **Step 6: `src/main/resources/mmocpg.mixins.json`**

```json
{
  "required": true,
  "minVersion": "0.8",
  "package": "dev.nategriff.mmocpg.mixin",
  "compatibilityLevel": "JAVA_21",
  "client": [],
  "injectors": {
    "defaultRequire": 1
  }
}
```

- [ ] **Step 7: `src/main/java/dev/nategriff/mmocpg/MmoCpgMod.java`**

```java
package dev.nategriff.mmocpg;

import net.fabricmc.api.ClientModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MmoCpgMod implements ClientModInitializer {
    public static final String MOD_ID = "mmocpg";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitializeClient() {
        LOGGER.info("MMO CPG vault mod initializing");
        // Task 16 wires LinkManager's saved-token load here.
        // Task 21 wires keybind/command registration here.
    }
}
```

- [ ] **Step 8: Manual test checkpoint**

Run: `cd adapters/minecraft && ./gradlew build`
Expected: `BUILD SUCCESSFUL`. If Loom fails to resolve the Minecraft/Fabric API dependencies, that's a version-pin or dependency-block-shape mismatch from Step 1 — go back to the generated scaffold and diff against what's here rather than guessing at a fix.

Then run: `./gradlew runClient`
Expected: a vanilla-looking Minecraft client window opens, and `MMO CPG vault mod initializing` appears in the log console Gradle prints to. **Stop here and confirm this with your human partner before proceeding to Task 15** — this is the first point real Minecraft involvement enters the plan, and everything after this depends on the dev environment actually working.

- [ ] **Step 9: Commit**

```bash
git add adapters/minecraft
git commit -m "feat(minecraft): scaffold Fabric mod project (MC 26.2)"
```

**Suggested model:** most capable (toolchain/version judgment calls, and the human checkpoint here gates everything downstream — a wrong scaffold wastes every later task).
**Human checkpoint:** yes — Step 8, confirm `runClient` launches before continuing.

---

## Task 15: Vault API HTTP client

**Files:**
- Create: `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/VaultApiClient.java`
- Test: `adapters/minecraft/src/test/java/dev/nategriff/mmocpg/VaultApiClientTest.java`

**Interfaces:**
- Produces: `VaultApiClient` — a plain-Java HTTP wrapper (no Minecraft API dependency at all, so no "verify before implementing" caveat applies here). Public methods every later task calls: `linkStart()`, `linkPoll(String code)`, `importItems(List<ImportItem> items)`, `createSession(String gameId, List<String> itemIds)`, `getSession(String sessionId)`, `getActiveSession(String gameId)`, `heartbeat(String sessionId, List<LiveItemState> states)`, `reconcile(String sessionId, List<LiveItemState> states)`, `getShopListing(String gameId)`, `buyShopItem(String gameId, String subcategory, long quantity)`, `sellShopItem(String gameId, String subcategory, long quantity)`, `getWallet()`, `getMyItems()`. Each returns a small typed record deserialized from the matching vault endpoint's JSON (shapes match this plan's Go handlers exactly — Tasks 4, 7-9, 11, plus the pre-existing Phase 0/0.5 wallet/items endpoints).

- [ ] **Step 1: Add the Gson dependency**

Modify `adapters/minecraft/build.gradle`'s `dependencies` block — Gson ships bundled with Minecraft itself, so it doesn't need a new Maven coordinate, but confirm it's on the compile classpath:

```gradle
    // Minecraft already bundles Gson at runtime; this just makes it visible at compile time too.
    compileOnly "com.google.code.gson:gson:2.11.0"
```

- [ ] **Step 2: Write the failing tests**

Java's built-in `HttpClient` makes these easy to test against a real local server rather than a mock — spin up a `com.sun.net.httpserver.HttpServer` in the test itself:

```java
package dev.nategriff.mmocpg;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VaultApiClientTest {
    private HttpServer server;
    private VaultApiClient client;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(null);
        server.start();
        client = new VaultApiClient("http://localhost:" + server.getAddress().getPort(), "test-token");
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private void respondJson(String path, String json) {
        server.createContext(path, exchange -> {
            byte[] body = json.getBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
    }

    @Test
    void linkStartParsesCodeAndExpiry() throws IOException, InterruptedException {
        respondJson("/api/adapter/link/start", "{\"code\":\"ABCD1234\",\"expiresAt\":\"2026-08-03T12:00:00Z\"}");
        VaultApiClient.LinkStartResponse resp = client.linkStart();
        assertEquals("ABCD1234", resp.code());
    }

    @Test
    void importItemsSendsBearerTokenAndParsesResult() throws IOException, InterruptedException {
        server.createContext("/api/players/me/items/import", exchange -> {
            assertEquals("Bearer test-token", exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "{\"imported\":[{\"id\":\"item-1\",\"subcategory\":\"Sword\",\"tier\":10,\"quantity\":1,\"vaultState\":\"Stored\",\"tags\":[\"enchant:sharpness:5\"]}],\"rejected\":[]}".getBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });

        VaultApiClient.ImportResult result = client.importItems(List.of(
            new VaultApiClient.ImportItem("minecraft:diamond_sword", 1, 1561L, 1561L, List.of(new VaultApiClient.EnchantmentReport("sharpness", 5)))
        ));
        assertEquals(1, result.imported().size());
        assertEquals("Sword", result.imported().get(0).subcategory());
        assertTrue(result.rejected().isEmpty());
    }
}
```

- [ ] **Step 3: Run to verify failure**

Run: `cd adapters/minecraft && ./gradlew test --tests VaultApiClientTest`
Expected: FAIL (class doesn't exist). Add `testImplementation 'org.junit.jupiter:junit-jupiter:5.11.0'` and `test { useJUnitPlatform() }` to `build.gradle` if the scaffold from Task 14 didn't already include a JUnit 5 setup (the standard `fabric-example-mod` template doesn't by default — add it now).

- [ ] **Step 4: Implement**

```java
package dev.nategriff.mmocpg;

import com.google.gson.Gson;
import com.google.gson.annotations.SerializedName;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Thin HTTP wrapper around the vault's player-facing /api surface. Every
 * method is a direct 1:1 mapping to one of this plan's Go handlers (Tasks
 * 4, 7-9, 11) — see each method's matching route for the exact request/
 * response JSON shape.
 */
public class VaultApiClient {
    private final String baseUrl;
    private final String bearerToken; // null before linking completes
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final Gson gson = new Gson();

    public VaultApiClient(String baseUrl, String bearerToken) {
        this.baseUrl = baseUrl;
        this.bearerToken = bearerToken;
    }

    public record LinkStartResponse(String code, @SerializedName("expiresAt") String expiresAt) {}
    public record LinkPollResponse(String status, String token, @SerializedName("playerId") String playerId) {}
    public record EnchantmentReport(String id, long level) {}
    public record ImportItem(
        @SerializedName("nativeItemId") String nativeItemId, long quantity,
        @SerializedName("currentDurability") Long currentDurability,
        @SerializedName("maxDurability") Long maxDurability,
        List<EnchantmentReport> enchantments
    ) {}
    public record CanonicalItem(
        String id, String category, String subcategory, long tier,
        String material, List<String> tags, long quantity, @SerializedName("vaultState") String vaultState
    ) {}
    public record WalletResponse(long balance) {}
    public record ImportRejection(@SerializedName("nativeItemId") String nativeItemId, String reason) {}
    public record ImportResult(List<CanonicalItem> imported, List<ImportRejection> rejected) {}
    public record LiveItemState(@SerializedName("itemId") String itemId, Double durability, Long quantity) {}
    public record SessionItem(CanonicalItem item, @SerializedName("nativeItemId") String nativeItemId, @SerializedName("durabilityFraction") Double durabilityFraction) {}
    public record SessionResponse(String id, @SerializedName("gameId") String gameId, String status, List<SessionItem> items) {}
    public record ShopListing(String category, String subcategory, @SerializedName("sellPrice") long sellPrice, @SerializedName("buyPrice") long buyPrice) {}

    private <T> T request(String method, String path, Object body, Class<T> responseType) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(15));
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        HttpRequest.BodyPublisher publisher = body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(gson.toJson(body));
        builder.method(method, publisher);

        HttpResponse<String> resp = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 400) {
            throw new VaultApiException(resp.statusCode(), resp.body());
        }
        if (responseType == Void.class) {
            return null;
        }
        return gson.fromJson(resp.body(), responseType);
    }

    public static class VaultApiException extends IOException {
        public final int statusCode;
        public VaultApiException(int statusCode, String body) {
            super("vault API error " + statusCode + ": " + body);
            this.statusCode = statusCode;
        }
    }

    public LinkStartResponse linkStart() throws IOException, InterruptedException {
        return request("POST", "/api/adapter/link/start", null, LinkStartResponse.class);
    }

    public LinkPollResponse linkPoll(String code) throws IOException, InterruptedException {
        return request("GET", "/api/adapter/link/poll?code=" + code, null, LinkPollResponse.class);
    }

    public ImportResult importItems(List<ImportItem> items) throws IOException, InterruptedException {
        return request("POST", "/api/players/me/items/import", Map.of("gameId", "minecraft", "items", items), ImportResult.class);
    }

    public SessionResponse createSession(String gameId, List<String> itemIds) throws IOException, InterruptedException {
        return request("POST", "/api/sessions", Map.of("gameId", gameId, "itemIds", itemIds), SessionResponse.class);
    }

    public SessionResponse getSession(String sessionId) throws IOException, InterruptedException {
        return request("GET", "/api/sessions/" + sessionId, null, SessionResponse.class);
    }

    public SessionResponse getActiveSession(String gameId) throws IOException, InterruptedException {
        return request("GET", "/api/players/me/sessions/active?gameId=" + gameId, null, SessionResponse.class);
    }

    public void heartbeat(String sessionId, List<LiveItemState> states) throws IOException, InterruptedException {
        request("POST", "/api/sessions/" + sessionId + "/heartbeat", Map.of("items", states), Void.class);
    }

    public void reconcile(String sessionId, List<LiveItemState> states) throws IOException, InterruptedException {
        request("POST", "/api/sessions/" + sessionId + "/reconcile", Map.of("items", states), Void.class);
    }

    public List<ShopListing> getShopListing(String gameId) throws IOException, InterruptedException {
        ShopListing[] result = request("GET", "/api/shop/" + gameId, null, ShopListing[].class);
        return List.of(result);
    }

    public WalletResponse getWallet() throws IOException, InterruptedException {
        return request("GET", "/api/players/me/wallet", null, WalletResponse.class);
    }

    public List<CanonicalItem> getMyItems() throws IOException, InterruptedException {
        CanonicalItem[] result = request("GET", "/api/players/me/items", null, CanonicalItem[].class);
        return List.of(result);
    }

    public void buyShopItem(String gameId, String subcategory, long quantity) throws IOException, InterruptedException {
        request("POST", "/api/shop/" + gameId + "/buy", Map.of("subcategory", subcategory, "quantity", quantity), Void.class);
    }

    public void sellShopItem(String gameId, String subcategory, long quantity) throws IOException, InterruptedException {
        request("POST", "/api/shop/" + gameId + "/sell", Map.of("subcategory", subcategory, "quantity", quantity), Void.class);
    }
}
```

- [ ] **Step 5: Run to verify pass**

Run: `cd adapters/minecraft && ./gradlew test --tests VaultApiClientTest`
Expected: PASS. This is a fully automated task despite living in the mod project — `VaultApiClient` has zero Minecraft API surface, so it needs no manual/in-game verification.

- [ ] **Step 6: Commit**

```bash
git add adapters/minecraft
git commit -m "feat(minecraft): add vault HTTP API client"
```

**Suggested model:** standard (many small record types to keep exactly aligned with the Go JSON shapes — mechanical but error-prone if rushed).
**Human checkpoint:** none — the JUnit test above is real automated coverage.

---

## Task 16: Device-link manager + token persistence

**Files:**
- Create: `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/LinkManager.java`
- Test: `adapters/minecraft/src/test/java/dev/nategriff/mmocpg/LinkManagerTest.java`

**Interfaces:**
- Consumes: `VaultApiClient` (Task 15).
- Produces: `LinkManager` with `Optional<String> loadSavedToken()`, `void startLinking(Consumer<String> onCodeReady, Runnable onLinked, Consumer<Exception> onError)` (kicks off `linkStart` + a background poll loop on a daemon thread, calling back on completion — screens in Task 18 subscribe to these callbacks), `State getState()` (`NOT_LINKED`, `LINKING`, `LINKED`), `void unlink()`.

- [ ] **Step 1: "Verify before implementing"**

The only Minecraft-specific call in this class is the config directory path. Confirm `net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir()` (returns `java.nio.file.Path`) still exists with that exact signature — it's one of Fabric Loader's oldest, most stable APIs, so this is a quick sanity check, not a real risk.

- [ ] **Step 2: Write the failing tests**

```java
package dev.nategriff.mmocpg;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class LinkManagerTest {
    @Test
    void loadSavedTokenReturnsEmptyWhenNoFileExists(@TempDir Path configDir) {
        LinkManager manager = new LinkManager(configDir, "http://localhost:8080");
        assertTrue(manager.loadSavedToken().isEmpty());
        assertEquals(LinkManager.State.NOT_LINKED, manager.getState());
    }

    @Test
    void loadSavedTokenReadsPersistedTokenAndSetsLinkedState(@TempDir Path configDir) throws Exception {
        Path modDir = configDir.resolve("mmocpg");
        Files.createDirectories(modDir);
        Files.writeString(modDir.resolve("adapter-token.json"), "{\"token\":\"saved-token-value\"}");

        LinkManager manager = new LinkManager(configDir, "http://localhost:8080");
        Optional<String> token = manager.loadSavedToken();
        assertEquals("saved-token-value", token.orElseThrow());
        assertEquals(LinkManager.State.LINKED, manager.getState());
    }

    @Test
    void saveTokenPersistsToConfigDir(@TempDir Path configDir) throws Exception {
        LinkManager manager = new LinkManager(configDir, "http://localhost:8080");
        manager.saveToken("new-token-value");

        Path savedFile = configDir.resolve("mmocpg").resolve("adapter-token.json");
        assertTrue(Files.exists(savedFile));
        assertTrue(Files.readString(savedFile).contains("new-token-value"));
        assertEquals(LinkManager.State.LINKED, manager.getState());
    }
}
```

- [ ] **Step 3: Run to verify failure**

Run: `cd adapters/minecraft && ./gradlew test --tests LinkManagerTest`
Expected: FAIL

- [ ] **Step 4: Implement**

```java
package dev.nategriff.mmocpg;

import com.google.gson.Gson;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Owns the device-code link flow and the resulting adapter token's on-disk
 * persistence. Everything here is plain Java except the config directory
 * path — no rendering, no game-thread concerns, so screens (Task 18) just
 * call this and react to its callbacks.
 */
public class LinkManager {
    public enum State { NOT_LINKED, LINKING, LINKED }

    private record TokenFile(String token) {}

    private final Path tokenFilePath;
    private final String baseUrl;
    private final Gson gson = new Gson();
    private State state = State.NOT_LINKED;
    private String currentToken;
    private ScheduledExecutorService pollExecutor;

    public LinkManager(Path configDir, String baseUrl) {
        this.tokenFilePath = configDir.resolve("mmocpg").resolve("adapter-token.json");
        this.baseUrl = baseUrl;
    }

    public State getState() {
        return state;
    }

    public Optional<String> loadSavedToken() {
        if (!Files.exists(tokenFilePath)) {
            return Optional.empty();
        }
        try {
            String json = Files.readString(tokenFilePath);
            TokenFile parsed = gson.fromJson(json, TokenFile.class);
            if (parsed == null || parsed.token() == null || parsed.token().isBlank()) {
                return Optional.empty();
            }
            currentToken = parsed.token();
            state = State.LINKED;
            return Optional.of(currentToken);
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    public void saveToken(String token) throws IOException {
        Files.createDirectories(tokenFilePath.getParent());
        Files.writeString(tokenFilePath, gson.toJson(new TokenFile(token)));
        currentToken = token;
        state = State.LINKED;
    }

    public void unlink() {
        try {
            Files.deleteIfExists(tokenFilePath);
        } catch (IOException ignored) {
            // Best-effort: state still flips to NOT_LINKED even if the file delete fails.
        }
        currentToken = null;
        state = State.NOT_LINKED;
    }

    public VaultApiClient buildClient() {
        return new VaultApiClient(baseUrl, currentToken);
    }

    /**
     * Starts the link flow: requests a code, hands it to onCodeReady for
     * display, then polls every 3s on a daemon background thread until the
     * dashboard confirms it (onLinked) or the code expires/errors (onError).
     * All three callbacks fire on the polling thread, not the game thread —
     * Task 18's screen must marshal back to the render thread itself before
     * touching any Minecraft rendering state.
     */
    public void startLinking(Consumer<String> onCodeReady, Runnable onLinked, Consumer<Exception> onError) {
        state = State.LINKING;
        VaultApiClient unauthenticatedClient = new VaultApiClient(baseUrl, null);
        pollExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "mmocpg-link-poll");
            t.setDaemon(true);
            return t;
        });

        try {
            VaultApiClient.LinkStartResponse started = unauthenticatedClient.linkStart();
            onCodeReady.accept(started.code());

            pollExecutor.scheduleAtFixedRate(() -> {
                try {
                    VaultApiClient.LinkPollResponse poll = unauthenticatedClient.linkPoll(started.code());
                    if ("pending".equals(poll.status())) {
                        return; // keep polling
                    }
                    if (poll.token() != null) {
                        saveToken(poll.token());
                        pollExecutor.shutdown();
                        onLinked.run();
                    }
                } catch (VaultApiClient.VaultApiException e) {
                    if (e.statusCode == 410) { // expired or already claimed
                        pollExecutor.shutdown();
                        onError.accept(e);
                    }
                    // transient errors: keep polling, don't surface every blip
                } catch (Exception e) {
                    pollExecutor.shutdown();
                    onError.accept(e);
                }
            }, 3, 3, TimeUnit.SECONDS);
        } catch (Exception e) {
            state = State.NOT_LINKED;
            onError.accept(e);
        }
    }
}
```

- [ ] **Step 5: Run to verify pass**

Run: `cd adapters/minecraft && ./gradlew test --tests LinkManagerTest`
Expected: PASS

- [ ] **Step 6: Commit**

```bash
git add adapters/minecraft
git commit -m "feat(minecraft): add device-link manager with persisted adapter token"
```

**Suggested model:** standard (concurrency — background polling thread + callback marshaling — needs care even without Minecraft API risk).
**Human checkpoint:** none — fully unit-testable.

---

## Task 17: Inventory scanner

**Files:**
- Create: `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/InventoryScanner.java`

**Interfaces:**
- Consumes: `net.minecraft.entity.player.PlayerEntity`.
- Produces: `static List<VaultApiClient.ImportItem> scanForImport(PlayerEntity player)`, `static void removeImportedStack(PlayerEntity player, int slotIndex)` (called after each successful import call, per the spec's stated client-trust responsibility — the mod must remove what it just sent to the vault).

No automated test for this task — it can't run outside a live `PlayerEntity`, which only exists inside a running game. Verify manually per Step 4.

- [ ] **Step 1: "Verify before implementing" — read this before writing any code below**

This task has the highest API-drift risk in the whole mod. Before implementing, open a decompiled `ItemStack` and `EnchantmentHelper` in IntelliJ (Loom's `genSources` task, or just navigate via "Go to Declaration" from any Minecraft class reference once the project's synced) and confirm:
1. `ItemStack.isDamageable()`, `getDamage()`, `getMaxDamage()` still exist as instance methods on `ItemStack` (they're convenience wrappers over the `DataComponentTypes.DAMAGE`/`MAX_DAMAGE` components introduced in 1.20.5 — this plan assumes the wrappers are still present in 26.2, a full version line later, which is exactly the kind of gap "verify before implementing" exists for).
2. The exact call shape for reading enchantments — this plan's best-confidence guess is `EnchantmentHelper.getEnchantments(stack)` returning an `ItemEnchantmentsComponent` with a `getEnchantments()` method returning `Set<RegistryEntry<Enchantment>>`, each entry's level read via `component.getLevel(entry)` and its string ID via `entry.getKey().orElseThrow().getValue().toString()`. Enchantment's registry API had multiple shape changes across 1.20.5-1.21.2 — if what you find in the decompiled source doesn't match this shape, use what you actually find; the method signature below (`scanForImport`) is what matters to the rest of the mod, not its internals.

- [ ] **Step 2: Implement (best-effort, verify per Step 1 before trusting)**

```java
package dev.nategriff.mmocpg;

import net.minecraft.component.type.ItemEnchantmentsComponent;
import net.minecraft.enchantment.Enchantment;
import net.minecraft.enchantment.EnchantmentHelper;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.registry.entry.RegistryEntry;

import java.util.ArrayList;
import java.util.List;

/**
 * Reads a player's live inventory into ImportItem candidates the vault's
 * catalog can look up. Only the main inventory + armor + offhand are
 * scanned (matches PlayerInventory's own slot grouping) — no ender chest,
 * per the spec's stated Phase 1 scope.
 */
public class InventoryScanner {
    private InventoryScanner() {}

    public static List<VaultApiClient.ImportItem> scanForImport(PlayerEntity player) {
        List<VaultApiClient.ImportItem> results = new ArrayList<>();
        PlayerInventory inventory = player.getInventory();
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (stack.isEmpty()) {
                continue;
            }
            results.add(toImportItem(stack));
        }
        return results;
    }

    private static VaultApiClient.ImportItem toImportItem(ItemStack stack) {
        String nativeItemId = Registries.ITEM.getId(stack.getItem()).toString();

        Long currentDurability = null;
        Long maxDurability = null;
        if (stack.isDamageable()) {
            maxDurability = (long) stack.getMaxDamage();
            currentDurability = maxDurability - stack.getDamage();
        }

        List<VaultApiClient.EnchantmentReport> enchantments = new ArrayList<>();
        ItemEnchantmentsComponent enchantComponent = EnchantmentHelper.getEnchantments(stack);
        for (RegistryEntry<Enchantment> entry : enchantComponent.getEnchantments()) {
            int level = enchantComponent.getLevel(entry);
            // .getPath() (not .toString()) — the vault stores/parses tags as
            // "enchant:<id>:<level>" (see the spec's tag format and Task 7's
            // fmt.Sprintf), a bare path like "sharpness" with no "minecraft:"
            // namespace prefix, or a real enchantment's tag would parse back
            // into 4 colon-separated parts instead of 3 in Task 20's claim
            // logic. Identifier.of("sharpness") defaults to the "minecraft"
            // namespace on the way back in, so round-tripping the bare path
            // loses nothing for vanilla enchantments.
            String id = entry.getKey().orElseThrow().getValue().getPath();
            enchantments.add(new VaultApiClient.EnchantmentReport(id, level));
        }

        return new VaultApiClient.ImportItem(nativeItemId, stack.getCount(), currentDurability, maxDurability, enchantments);
    }

    /** Called once per successfully-imported stack, right after the vault confirms the mint. */
    public static void removeImportedStack(PlayerEntity player, int slotIndex) {
        player.getInventory().getStack(slotIndex).setCount(0);
    }
}
```

- [ ] **Step 3: Build check**

Run: `cd adapters/minecraft && ./gradlew build`
Expected: compiles cleanly. A compile error here means Step 1's verification found a different API shape — fix the internals of `toImportItem` to match what actually exists, keeping `scanForImport`'s and `removeImportedStack`'s signatures unchanged so Task 19 (Import tab) doesn't need to change.

- [ ] **Step 4: Manual test checkpoint**

Run: `./gradlew runClient`, create a singleplayer world in creative mode, give yourself a Sharpness V + Unbreaking III diamond sword (`/give @s minecraft:diamond_sword[minecraft:enchantments={levels:{"minecraft:sharpness":5,"minecraft:unbreaking":3}}]` — the exact `/give` NBT/component syntax may itself need adjusting for 26.2, another good cross-check for Step 1's findings) and some damaged tools. From a temporary debug hook (a keybind or a chat command that just logs `InventoryScanner.scanForImport(player)`'s output — wire something minimal and throwaway for this check, not part of the mod's real UI) confirm the scanned output lists the sword's correct `nativeItemId`, `currentDurability`/`maxDurability`, and both enchantments with correct levels. **Report back what you see before this task is marked complete** — this is the task most likely to need a code fix based on what 26.2 actually does, and with real names in the jar now, the fix should be a straightforward rename once you see the actual method in IntelliJ, not a mapping-lookup exercise.

- [ ] **Step 5: Commit**

```bash
git add adapters/minecraft
git commit -m "feat(minecraft): add inventory scanner for vault import"
```

**Suggested model:** most capable (explicitly the highest API-uncertainty task in the plan).
**Human checkpoint:** yes — Step 4, mandatory before marking complete.

---

## Task 18: VaultScreen shell + Link/Wallet tabs

**Files:**
- Create: `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/gui/VaultScreen.java`
- Create: `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/gui/VaultTab.java`
- Create: `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/gui/LinkTab.java`
- Create: `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/gui/WalletTab.java`

**Interfaces:**
- Consumes: `LinkManager` (Task 16), `VaultApiClient` (Task 15).
- Produces: `VaultTab` interface (`void build(VaultScreen screen)`, called on tab switch to populate widgets), `VaultScreen` (the tabbed container every later screen task adds a tab to), `LinkTab`, `WalletTab`.

- [ ] **Step 1: "Verify before implementing"**

Confirm these still exist with roughly this shape in 26.2 (all have been stable since ~1.20 in the last version line I have confident knowledge of, so likely lower-risk than Task 17's inventory/enchantment APIs, but check via IntelliJ "Go to Declaration" before trusting — the real native names now visible in the decompiled/unobfuscated source make this a quick check): `net.minecraft.client.gui.screen.Screen` (constructor takes a `Text title`; `init()` is where widgets get added; `render(DrawContext, int mouseX, int mouseY, float delta)` calls `super.render(...)` then custom drawing; `clearChildren()` removes all added widgets), `net.minecraft.client.gui.widget.ButtonWidget` (built via `ButtonWidget.builder(Text, ButtonWidget.PressAction).dimensions(x, y, width, height).build()`), `net.minecraft.client.gui.DrawContext.drawText(TextRenderer, Text, int x, int y, int color, boolean shadow)`.

- [ ] **Step 2: `VaultTab.java`**

```java
package dev.nategriff.mmocpg.gui;

import net.minecraft.client.gui.DrawContext;

/** One tab's content within VaultScreen — link, wallet, my vault, import, checkout, shop. */
public interface VaultTab {
    String label();

    /** Called once when this tab becomes active: add widgets via screen.addDrawableChild(...). */
    void build(VaultScreen screen);

    /** Called every frame this tab is active, after VaultScreen's own chrome renders. */
    default void renderExtra(DrawContext context, int mouseX, int mouseY, float delta) {}
}
```

- [ ] **Step 3: `VaultScreen.java`**

```java
package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.LinkManager;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;

import java.util.List;

public class VaultScreen extends Screen {
    private final LinkManager linkManager;
    private final List<VaultTab> tabs;
    private VaultTab activeTab;

    public VaultScreen(LinkManager linkManager) {
        super(Text.literal("MMO CPG Vault"));
        this.linkManager = linkManager;
        boolean linked = linkManager.getState() == LinkManager.State.LINKED;
        this.tabs = linked
            ? List.of(new WalletTab(), /* Task 19 */ /* Task 20 */ new LinkTab())
            : List.of(new LinkTab());
        this.activeTab = tabs.get(0);
    }

    public LinkManager linkManager() {
        return linkManager;
    }

    public VaultApiClient client() {
        return linkManager.buildClient();
    }

    @Override
    protected void init() {
        int tabX = this.width / 2 - (tabs.size() * 60) / 2;
        for (VaultTab tab : tabs) {
            ButtonWidget tabButton = ButtonWidget.builder(Text.literal(tab.label()), b -> switchTo(tab))
                .dimensions(tabX, 20, 56, 20)
                .build();
            this.addDrawableChild(tabButton);
            tabX += 60;
        }
        activeTab.build(this);
    }

    private void switchTo(VaultTab tab) {
        this.clearChildren();
        this.activeTab = tab;
        this.init(); // re-adds tab buttons, then the new tab's build() re-populates its own widgets
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        this.renderBackground(context, mouseX, mouseY, delta);
        super.render(context, mouseX, mouseY, delta);
        activeTab.renderExtra(context, mouseX, mouseY, delta);
    }

    @Override
    public boolean shouldPause() {
        return false;
    }
}
```

Note the `switchTo` re-entrancy: calling `this.init()` from inside a button's click handler re-adds every tab button plus the newly active tab's widgets — this relies on `clearChildren()` fully resetting state first. If this causes duplicate-widget or layout bugs in Step 5's manual check, an alternative is a dedicated `rebuildTabButtons()` + `activeTab.build(this)` pair instead of re-calling `init()` wholesale; try the simpler version first.

- [ ] **Step 4: `LinkTab.java`**

```java
package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.LinkManager;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;

public class LinkTab implements VaultTab {
    private String statusMessage = "Not linked to a vault yet.";

    @Override
    public String label() {
        return "Link";
    }

    @Override
    public void build(VaultScreen screen) {
        LinkManager linkManager = screen.linkManager();
        if (linkManager.getState() == LinkManager.State.LINKED) {
            statusMessage = "Linked! Reopen this screen to see your vault.";
            return;
        }
        screen.addDrawableChild(ButtonWidget.builder(Text.literal("Link this game to your vault"), b -> {
            statusMessage = "Requesting a code...";
            linkManager.startLinking(
                code -> statusMessage = "Enter this code on the dashboard: " + code,
                () -> statusMessage = "Linked! Reopen this screen.",
                err -> statusMessage = "Link failed: " + err.getMessage()
            );
        }).dimensions(screen.width / 2 - 100, screen.height / 2 - 10, 200, 20).build());
    }

    @Override
    public void renderExtra(DrawContext context, int mouseX, int mouseY, float delta) {
        // Callers of LinkManager.startLinking fire on a background thread (see Task 16) —
        // statusMessage is only ever read here on the render thread, written there, so this
        // is a plain String field, not something needing explicit synchronization for a
        // single-writer/single-reader read of a reference assignment.
    }
}
```

- [ ] **Step 5: `WalletTab.java`**

`VaultApiClient.getWallet()` (Task 15) already exists — this tab is just rendering its result. `TextWidget.builder(...)` is a "verify before implementing" item per this task's Step 1 (less certain than `ButtonWidget`'s factory); if it doesn't exist in 26.2's API, fall back to a plain `String` field rendered via `renderExtra`'s `context.drawText(...)`, same pattern `MyVaultTab` (Task 19) uses:

```java
package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.text.Text;

public class WalletTab implements VaultTab {
    @Override
    public String label() {
        return "Wallet";
    }

    @Override
    public void build(VaultScreen screen) {
        try {
            VaultApiClient.WalletResponse wallet = screen.client().getWallet();
            screen.addDrawableChild(net.minecraft.client.gui.widget.TextWidget.builder(
                Text.literal("Coins: " + wallet.balance()), screen.getTextRenderer()
            ).build());
        } catch (Exception e) {
            // leave the tab blank on failure; a real error banner is a nice-to-have, not required for Phase 1's done-when criteria
        }
    }
}
```

- [ ] **Step 7: Manual test checkpoint**

`./gradlew runClient`, bind a temporary debug key (or reuse the eventual real keybind from Task 21 if it's already merged) to open `new VaultScreen(linkManager)`. Confirm: the screen opens without crashing, the Link tab shows the "Link this game" button when unlinked, clicking it displays a code, and (using the dashboard from Task 23, once it exists — for now confirm via the vault's `POST /api/players/me/link-device` through curl/Postman) confirms it, and the screen transitions to "Linked!" on next open with the Wallet tab showing a real balance.

- [ ] **Step 8: Commit**

```bash
git add adapters/minecraft
git commit -m "feat(minecraft): add VaultScreen shell with Link and Wallet tabs"
```

**Suggested model:** most capable (first real GUI code — establishes the pattern every later tab copies, worth getting right).
**Human checkpoint:** yes — Step 7.

---

## Task 19: My Vault + Import tabs

**Files:**
- Create: `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/gui/MyVaultTab.java`
- Create: `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/gui/ImportTab.java`
- Modify: `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/gui/VaultScreen.java` (add both to the linked-state tab list)

**Interfaces:**
- Consumes: `VaultApiClient` (Task 15), `InventoryScanner` (Task 17).

- [ ] **Step 1: `MyVaultTab.java`**

No scrolling widget — Phase 1's vault won't hold enough items during dev/testing to need one (YAGNI; revisit if it becomes a real problem). Lists up to what fits on screen, drawn as plain text rows via `renderExtra`, not as widgets (nothing here is clickable in Phase 1):

```java
package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.text.Text;

import java.util.List;

public class MyVaultTab implements VaultTab {
    private List<VaultApiClient.CanonicalItem> items = List.of();
    private String errorMessage;

    @Override
    public String label() {
        return "My Vault";
    }

    @Override
    public void build(VaultScreen screen) {
        try {
            items = screen.client().getMyItems();
        } catch (Exception e) {
            errorMessage = "Failed to load vault: " + e.getMessage();
        }
    }

    @Override
    public void renderExtra(DrawContext context, int mouseX, int mouseY, float delta) {
        if (errorMessage != null) {
            context.drawText(net.minecraft.client.MinecraftClient.getInstance().textRenderer, Text.literal(errorMessage), 20, 50, 0xFF5555, false);
            return;
        }
        int y = 50;
        int maxRows = 15;
        for (int i = 0; i < Math.min(items.size(), maxRows); i++) {
            VaultApiClient.CanonicalItem item = items.get(i);
            String row = String.format("%s (T%d) x%d [%s]", item.subcategory(), item.tier(), item.quantity(), item.vaultState());
            context.drawText(net.minecraft.client.MinecraftClient.getInstance().textRenderer, Text.literal(row), 20, y, 0xFFFFFF, false);
            y += 12;
        }
        if (items.size() > maxRows) {
            context.drawText(net.minecraft.client.MinecraftClient.getInstance().textRenderer, Text.literal("...and " + (items.size() - maxRows) + " more"), 20, y, 0xAAAAAA, false);
        }
    }
}
```

- [ ] **Step 2: `ImportTab.java`**

```java
package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.InventoryScanner;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;

import java.util.List;

public class ImportTab implements VaultTab {
    private String statusMessage = "";

    @Override
    public String label() {
        return "Import";
    }

    @Override
    public void build(VaultScreen screen) {
        var player = MinecraftClient.getInstance().player;
        if (player == null) {
            return;
        }
        List<VaultApiClient.ImportItem> scanned = InventoryScanner.scanForImport(player);
        screen.addDrawableChild(ButtonWidget.builder(
            Text.literal("Send " + scanned.size() + " item(s) to vault"),
            b -> {
                try {
                    VaultApiClient.ImportResult result = screen.client().importItems(scanned);
                    statusMessage = "Imported " + result.imported().size() + ", rejected " + result.rejected().size();
                    // Only remove stacks the vault actually accepted — reconcile by
                    // matching InventoryScanner's original slot scan against
                    // result.rejected() nativeItemIds, removing everything else.
                    // Left as a small follow-up wiring pass: InventoryScanner.scanForImport
                    // doesn't currently return slot indices alongside each ImportItem,
                    // which this reconciliation needs — extend its return type to pair
                    // (slotIndex, ImportItem) before wiring the removal call for real.
                } catch (Exception e) {
                    statusMessage = "Import failed: " + e.getMessage();
                }
            }
        ).dimensions(screen.width / 2 - 100, screen.height / 2 - 10, 200, 20).build());
    }
}
```

The removal-wiring follow-up called out inline is real remaining work, not a placeholder for its own sake: it's a one-line type change to `InventoryScanner.scanForImport`'s return type (`List<Map.Entry<Integer, VaultApiClient.ImportItem>>` or a small local record pairing slot index with the item) plus updating `ImportTab`'s button handler to call `InventoryScanner.removeImportedStack` for every slot whose item made it into `result.imported()`. Do this as part of implementing this task, not deferred further — it's flagged inline because it depends on Task 17's exact method signature, which this task's implementer will have fresh in context.

- [ ] **Step 3: Wire both tabs into `VaultScreen`'s linked-state tab list**

```java
this.tabs = linked
    ? List.of(new WalletTab(), new MyVaultTab(), new ImportTab(), new LinkTab())
    : List.of(new LinkTab());
```

- [ ] **Step 4: Manual test checkpoint**

`./gradlew runClient`, open the vault screen while linked, give yourself a few items via `/give`, open the Import tab, click "Send N item(s) to vault," confirm the status message reports imported count, reopen the My Vault tab and confirm the items appear with correct subcategory/tier. Confirm the imported items actually disappeared from your in-game inventory once the removal-wiring follow-up (Step 2) is implemented.

- [ ] **Step 5: Commit**

```bash
git add adapters/minecraft
git commit -m "feat(minecraft): add My Vault and Import tabs"
```

**Suggested model:** most capable (the removal-wiring follow-up requires connecting Task 17 and this task's data shapes correctly — real integration judgment, not rote widget code).
**Human checkpoint:** yes — Step 4.

---

## Task 20: Checkout + Shop tabs

**Files:**
- Create: `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/gui/CheckoutTab.java`
- Create: `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/gui/ShopTab.java`
- Modify: `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/gui/VaultScreen.java` (add both to the linked-state tab list)

**Interfaces:**
- Consumes: `VaultApiClient` (Task 15).

- [ ] **Step 1: "Verify before implementing" — same risk profile as Task 17**

`CheckoutTab`'s claim logic constructs and spawns native `ItemStack`s — the write-direction mirror of Task 17's read-direction inventory scan, and just as likely to need adjustment once checked against 26.2's actual API. Before trusting the code below, confirm: `new ItemStack(ItemConvertible, int count)`'s constructor shape, `ItemStack.setDamage(int)`, and re-applying enchantments — this plan's best-confidence guess is building a fresh `ItemEnchantmentsComponent` via its `Builder` (`new ItemEnchantmentsComponent.Builder(ItemEnchantmentsComponent.DEFAULT)`, `.add(RegistryEntry<Enchantment>, int level)`, `.build()`) and setting it with `stack.set(DataComponentTypes.ENCHANTMENTS, component)`. If the decompiled source shows a different shape, use it — keep `claimItems`'s method signature (`List<VaultApiClient.SessionItem> → void`, giving each stack to the player) stable since nothing else in the mod calls into this method's internals.

- [ ] **Step 2: `CheckoutTab.java`**

```java
package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.ItemEnchantmentsComponent;
import net.minecraft.enchantment.Enchantment;
import net.minecraft.enchantment.EnchantmentHelper;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

import java.util.List;
import java.util.Optional;

public class CheckoutTab implements VaultTab {
    private VaultApiClient.SessionResponse activeSession;
    private String statusMessage = "";

    @Override
    public String label() {
        return "Checkout";
    }

    @Override
    public void build(VaultScreen screen) {
        try {
            activeSession = screen.client().getActiveSession("minecraft");
        } catch (VaultApiClient.VaultApiException e) {
            if (e.statusCode == 404) {
                statusMessage = "No active checkout — start one on the dashboard.";
            } else {
                statusMessage = "Failed to check for a session: " + e.getMessage();
            }
            return;
        } catch (Exception e) {
            statusMessage = "Failed to check for a session: " + e.getMessage();
            return;
        }

        statusMessage = "Active session with " + activeSession.items().size() + " item(s).";
        screen.addDrawableChild(ButtonWidget.builder(Text.literal("Claim"), b -> {
            PlayerEntity player = MinecraftClient.getInstance().player;
            if (player == null) {
                return;
            }
            claimItems(player, activeSession.items());
            statusMessage = "Claimed " + activeSession.items().size() + " item(s).";
        }).dimensions(screen.width / 2 - 100, screen.height / 2 - 10, 200, 20).build());
    }

    private void claimItems(PlayerEntity player, List<VaultApiClient.SessionItem> items) {
        for (VaultApiClient.SessionItem sessionItem : items) {
            Identifier itemId = Identifier.of(sessionItem.nativeItemId());
            ItemStack stack = new ItemStack(Registries.ITEM.get(itemId), (int) sessionItem.item().quantity());

            if (stack.isDamageable() && sessionItem.durabilityFraction() != null) {
                int maxDamage = stack.getMaxDamage();
                int currentDamage = maxDamage - (int) Math.round(sessionItem.durabilityFraction() * maxDamage);
                stack.setDamage(currentDamage);
            }

            ItemEnchantmentsComponent.Builder enchantBuilder = new ItemEnchantmentsComponent.Builder(ItemEnchantmentsComponent.DEFAULT);
            for (String tag : sessionItem.item().tags()) {
                if (!tag.startsWith("enchant:")) {
                    continue;
                }
                String[] parts = tag.split(":");
                if (parts.length != 3) {
                    continue;
                }
                Identifier enchantId = Identifier.of(parts[1]);
                int level = Integer.parseInt(parts[2]);
                Optional<RegistryEntry.Reference<Enchantment>> entry = Registries.ENCHANTMENT.getEntry(enchantId);
                entry.ifPresent(e -> enchantBuilder.add(e, level));
            }
            stack.set(DataComponentTypes.ENCHANTMENTS, enchantBuilder.build());

            if (!player.getInventory().insertStack(stack)) {
                player.dropItem(stack, false);
            }
        }
    }
}
```

Enchantment tag parsing (`tag.split(":")`) assumes enchantment IDs never contain a colon themselves — true for vanilla IDs (`sharpness`, not `minecraft:sharpness`, since `EnchantmentHelper`'s ID extraction in Task 17 already strips the namespace via `.getValue()`) but confirm this holds if Task 17's verification pass changed how the ID is captured there.

- [ ] **Step 2: `ShopTab.java`**

Fixed-quantity buttons (Buy 1 / Sell 1) rather than a quantity text field — deliberate scope simplification for Phase 1 (YAGNI; a `TextFieldWidget` per-row adds real complexity for a "done when" criterion that only needs *a* sale to work, not a flexible one):

```java
package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;

import java.util.List;

public class ShopTab implements VaultTab {
    private List<VaultApiClient.ShopListing> listings = List.of();
    private String statusMessage = "";

    @Override
    public String label() {
        return "Shop";
    }

    @Override
    public void build(VaultScreen screen) {
        try {
            listings = screen.client().getShopListing("minecraft");
        } catch (Exception e) {
            statusMessage = "Failed to load shop: " + e.getMessage();
            return;
        }
        int y = 50;
        for (VaultApiClient.ShopListing listing : listings) {
            final String subcategory = listing.subcategory();
            screen.addDrawableChild(ButtonWidget.builder(Text.literal("Sell 1"), b -> sell(screen, subcategory))
                .dimensions(20, y, 60, 18).build());
            screen.addDrawableChild(ButtonWidget.builder(Text.literal("Buy 1"), b -> buy(screen, subcategory))
                .dimensions(90, y, 60, 18).build());
            y += 22;
        }
    }

    private void sell(VaultScreen screen, String subcategory) {
        try {
            screen.client().sellShopItem("minecraft", subcategory, 1);
            statusMessage = "Sold 1 " + subcategory;
        } catch (Exception e) {
            statusMessage = "Sell failed: " + e.getMessage();
        }
    }

    private void buy(VaultScreen screen, String subcategory) {
        try {
            screen.client().buyShopItem("minecraft", subcategory, 1);
            statusMessage = "Bought 1 " + subcategory;
        } catch (Exception e) {
            statusMessage = "Buy failed: " + e.getMessage();
        }
    }

    @Override
    public void renderExtra(DrawContext context, int mouseX, int mouseY, float delta) {
        int y = 50;
        for (VaultApiClient.ShopListing listing : listings) {
            String label = listing.subcategory() + " — sell " + listing.sellPrice() + " / buy " + listing.buyPrice();
            context.drawText(MinecraftClient.getInstance().textRenderer, Text.literal(label), 160, y + 5, 0xFFFFFF, false);
            y += 22;
        }
        if (!statusMessage.isEmpty()) {
            context.drawText(MinecraftClient.getInstance().textRenderer, Text.literal(statusMessage), 20, y + 10, 0xAAFFAA, false);
        }
    }
}
```

- [ ] **Step 3: Wire both into `VaultScreen`**

```java
this.tabs = linked
    ? List.of(new WalletTab(), new MyVaultTab(), new ImportTab(), new CheckoutTab(), new ShopTab(), new LinkTab())
    : List.of(new LinkTab());
```

- [ ] **Step 4: Manual test checkpoint**

`./gradlew runClient`: on the Shop tab, buy some coal (needs existing coin balance — sell some first via the Import+Shop flow from Tasks 19/this task), confirm the status message and a subsequent My Vault tab refresh show the purchase landed as a `Stored` item. On the Checkout tab, create a session from the dashboard (Task 24, once it exists — or directly via the vault's `/api/sessions` endpoint with curl for now) and confirm this tab detects it and shows the item count.

- [ ] **Step 5: Commit**

```bash
git add adapters/minecraft
git commit -m "feat(minecraft): add Checkout and Shop tabs"
```

**Suggested model:** standard (mostly repeats Task 18/19's established button/tab pattern; the claim-to-inventory reverse-scan work explicitly deferred to a follow-up rather than bundled here).
**Human checkpoint:** yes — Step 4.

---

## Task 21: Keybind + `/vault` command

**Files:**
- Create: `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/ModKeybindings.java`
- Create: `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/VaultCommand.java`
- Modify: `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/MmoCpgMod.java`

**Interfaces:**
- Consumes: `VaultScreen` (Task 18), `LinkManager` (Task 16, constructed once here using `FabricLoader.getInstance().getConfigDir()` and a configurable base URL — hardcode `http://localhost:8080` for Phase 1 dev; a real settings screen for a custom vault URL is out of scope, same YAGNI reasoning as Task 20's fixed-quantity shop buttons).

- [ ] **Step 1: "Verify before implementing"**

Confirm `net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper.registerKeyBinding` and `net.minecraft.client.option.KeyBinding`'s constructor shape, and `net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback`/`ClientCommandManager.literal(...)` for the `/vault` command — both are Fabric API (not raw Minecraft), which tends to be more stable across MC versions than raw game code, but confirm against the Fabric API 0.141.6 Javadocs/source before trusting the exact factory method names below.

- [ ] **Step 2: `ModKeybindings.java`**

```java
package dev.nategriff.mmocpg;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import org.lwjgl.glfw.GLFW;

import dev.nategriff.mmocpg.gui.VaultScreen;

public class ModKeybindings {
    private static KeyBinding openVaultKey;

    public static void register(LinkManager linkManager) {
        openVaultKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
            "key.mmocpg.open_vault", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_V, "category.mmocpg.general"
        ));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openVaultKey.wasPressed()) {
                if (client.currentScreen == null) {
                    client.setScreen(new VaultScreen(linkManager));
                }
            }
        });
    }
}
```

`"key.mmocpg.open_vault"` and `"category.mmocpg.general"` need matching entries in `src/main/resources/assets/mmocpg/lang/en_us.json` (create it: `{"key.mmocpg.open_vault": "Open Vault", "category.mmocpg.general": "MMO CPG"}`) or the keybind shows a raw translation key in the controls menu instead of readable text.

- [ ] **Step 3: `VaultCommand.java`**

```java
package dev.nategriff.mmocpg;

import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;

import dev.nategriff.mmocpg.gui.VaultScreen;

public class VaultCommand {
    public static void register(LinkManager linkManager) {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
            dispatcher.register(ClientCommandManager.literal("vault").executes(ctx -> {
                openScreen(ctx, linkManager);
                return 1;
            }))
        );
    }

    private static void openScreen(CommandContext<FabricClientCommandSource> ctx, LinkManager linkManager) {
        ctx.getSource().getClient().execute(() -> ctx.getSource().getClient().setScreen(new VaultScreen(linkManager)));
    }
}
```

`/vault` is the fallback entry point per the spec's stated design ("a `/vault` command as a fallback") — same screen the keybind opens, just reachable without rebinding a key.

- [ ] **Step 4: Wire both into `MmoCpgMod.onInitializeClient`**

```java
@Override
public void onInitializeClient() {
    LOGGER.info("MMO CPG vault mod initializing");
    LinkManager linkManager = new LinkManager(
        net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir(),
        "http://localhost:8080"
    );
    linkManager.loadSavedToken();
    ModKeybindings.register(linkManager);
    VaultCommand.register(linkManager);
}
```

- [ ] **Step 5: Manual test checkpoint**

`./gradlew runClient`, load into a world, press `V` — confirm `VaultScreen` opens. Close it, type `/vault` in chat — confirm it opens the same screen. Check the controls menu (Options → Controls) shows "Open Vault" under an "MMO CPG" category with readable labels, not raw translation keys.

- [ ] **Step 6: Commit**

```bash
git add adapters/minecraft
git commit -m "feat(minecraft): add keybind and /vault command entry points"
```

**Suggested model:** standard (Fabric API usage, moderate confidence, but low complexity once verified).
**Human checkpoint:** yes — Step 5. This is also the natural point to declare the Fabric mod's core loop feature-complete and do a full end-to-end manual pass (link → import → checkout on dashboard → claim in a fresh world → sell in shop) mirroring Task 13's automated contract test, entirely by hand.

---

## Task 22: Extract ItemsView with real categorized display

**Files:**
- Create: `dashboard/src/views/ItemsView.tsx`, `dashboard/src/views/ItemsView.test.tsx`
- Modify: `dashboard/src/App.tsx` (replace inline `<ul>` with `<ItemsView items={items} />`, add tab nav)
- Modify: `dashboard/src/App.test.tsx` (existing item-list assertions move to `ItemsView.test.tsx`; `App.test.tsx` keeps only its own login/loading-state assertions)

**Interfaces:**
- Consumes: `CanonicalItem` type (existing, `api.ts`).
- Produces: `ItemsView({ items }: { items: CanonicalItem[] })`.

- [ ] **Step 1: Write the failing test**

```tsx
import { render, screen } from "@testing-library/react";
import { describe, it, expect } from "vitest";
import ItemsView from "./ItemsView";
import type { CanonicalItem } from "../api";

describe("ItemsView", () => {
  it("shows an empty state with no items", () => {
    render(<ItemsView items={[]} />);
    expect(screen.getByText("No items yet.")).toBeInTheDocument();
  });

  it("shows category, tier, material, and quantity for each item", () => {
    const items: CanonicalItem[] = [
      {
        id: "item-1", ownerId: "p1", category: "Weapon", subcategory: "Sword",
        tier: 10, material: "Diamond", stats: {}, quantity: 1,
        originGame: "minecraft", originItemId: "minecraft:diamond_sword",
        tags: ["enchant:sharpness:5"], vaultState: "Stored",
      },
    ];
    render(<ItemsView items={items} />);
    expect(screen.getByText(/Sword/)).toBeInTheDocument();
    expect(screen.getByText(/Diamond/)).toBeInTheDocument();
    expect(screen.getByText(/T10/)).toBeInTheDocument();
    expect(screen.getByText(/Stored/)).toBeInTheDocument();
  });
});
```

- [ ] **Step 2: Run to verify failure**

Run: `cd dashboard && npm test -- ItemsView`
Expected: FAIL (module not found)

- [ ] **Step 3: Implement**

```tsx
import type { CanonicalItem } from "../api";

export default function ItemsView({ items }: { items: CanonicalItem[] }) {
  if (items.length === 0) {
    return <p>No items yet.</p>;
  }
  return (
    <ul>
      {items.map((item) => (
        <li key={item.id}>
          {item.category} — {item.subcategory}
          {item.material ? ` (${item.material})` : ""} — T{item.tier} — x{item.quantity} —{" "}
          {item.vaultState}
        </li>
      ))}
    </ul>
  );
}
```

- [ ] **Step 4: Wire into `App.tsx`**

Replace the existing inline items `<ul>`/empty-state block (the `{items.length === 0 ? ... : <ul>...}` currently under `<h2>Your items</h2>`) with `<ItemsView items={items} />`, keeping the `<h2>Your items</h2>` heading. Add the import: `import ItemsView from "./views/ItemsView";`.

Also add basic tab state so Tasks 23-25's views have somewhere to plug in, replacing the single always-rendered layout:

```tsx
const [view, setView] = useState<"items" | "link" | "checkout" | "shop">("items");
// ...
<nav>
  <button onClick={() => setView("items")}>Items</button>
  <button onClick={() => setView("link")}>Link Device</button>
  <button onClick={() => setView("checkout")}>Checkout</button>
  <button onClick={() => setView("shop")}>Shop</button>
</nav>
{view === "items" && (
  <>
    <h2>Your items</h2>
    <ItemsView items={items} />
  </>
)}
```

(Tasks 23-25 each add their own `{view === "..." && <...View />}` block here — don't render all four unconditionally.)

- [ ] **Step 5: Move the pre-existing item-list assertions out of `App.test.tsx`**

`App.test.tsx`'s `"shows items when logged in with a non-empty item list"` test currently asserts on rendered item text directly. Since `ItemsView.test.tsx` (Step 1) now covers that rendering logic in isolation, simplify that `App.test.tsx` test to only assert the tab nav renders and clicking "Items" (or the default view) shows *some* item content — don't duplicate every assertion `ItemsView.test.tsx` already makes.

- [ ] **Step 6: Run to verify pass**

Run: `cd dashboard && npm test`
Expected: PASS (all dashboard tests)

- [ ] **Step 7: Commit**

```bash
git add dashboard/src/views/ItemsView.tsx dashboard/src/views/ItemsView.test.tsx dashboard/src/App.tsx dashboard/src/App.test.tsx
git commit -m "feat(dashboard): extract ItemsView with real categorized display, add tab nav"
```

**Suggested model:** cheap/haiku (extraction + straightforward rendering, complete spec).
**Human checkpoint:** none.

---

## Task 23: LinkView

**Files:**
- Create: `dashboard/src/views/LinkView.tsx`, `dashboard/src/views/LinkView.test.tsx`
- Modify: `dashboard/src/api.ts` (add `linkDevice`)
- Modify: `dashboard/src/App.tsx` (add `{view === "link" && <LinkView />}`)

**Interfaces:**
- Produces: `dashboard/src/api.ts`: `linkDevice(code: string): Promise<void>`. `LinkView()` component.

- [ ] **Step 1: Add the API function**

```ts
export async function linkDevice(code: string): Promise<void> {
  const res = await fetch("/api/players/me/link-device", {
    method: "POST",
    credentials: "include",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ code }),
  });
  if (!res.ok) {
    const message = await res.text();
    throw new Error(message || `POST link-device failed: ${res.status}`);
  }
}
```

- [ ] **Step 2: Write the failing test**

```tsx
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import LinkView from "./LinkView";

describe("LinkView", () => {
  beforeEach(() => vi.restoreAllMocks());

  it("submits the entered code and shows a success message", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue({ ok: true, status: 200, text: async () => "" });
    render(<LinkView />);

    await userEvent.type(screen.getByLabelText(/code/i), "ABCD1234");
    await userEvent.click(screen.getByRole("button", { name: /link/i }));

    expect(await screen.findByText(/linked/i)).toBeInTheDocument();
    expect(globalThis.fetch).toHaveBeenCalledWith(
      "/api/players/me/link-device",
      expect.objectContaining({ method: "POST" }),
    );
  });

  it("shows an error message on an invalid code", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue({ ok: false, status: 400, text: async () => "invalid or expired code" });
    render(<LinkView />);

    await userEvent.type(screen.getByLabelText(/code/i), "WRONG");
    await userEvent.click(screen.getByRole("button", { name: /link/i }));

    expect(await screen.findByText(/invalid or expired code/i)).toBeInTheDocument();
  });
});
```

- [ ] **Step 3: Run to verify failure**

Run: `cd dashboard && npm test -- LinkView`
Expected: FAIL

- [ ] **Step 4: Implement**

```tsx
import { useState } from "react";
import { linkDevice } from "../api";

export default function LinkView() {
  const [code, setCode] = useState("");
  const [status, setStatus] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  async function handleSubmit(e: React.FormEvent) {
    e.preventDefault();
    setSubmitting(true);
    setStatus(null);
    try {
      await linkDevice(code);
      setStatus("Device linked! Return to Minecraft.");
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Link failed");
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <div>
      <h2>Link Device</h2>
      <p>Enter the code shown in the Minecraft mod.</p>
      <form onSubmit={handleSubmit}>
        <label htmlFor="link-code">Code</label>
        <input id="link-code" value={code} onChange={(e) => setCode(e.target.value)} />
        <button type="submit" disabled={submitting}>
          Link
        </button>
      </form>
      {status && <p>{status}</p>}
    </div>
  );
}
```

- [ ] **Step 5: Wire into `App.tsx`**

```tsx
import LinkView from "./views/LinkView";
// ...
{view === "link" && <LinkView />}
```

- [ ] **Step 6: Run to verify pass**

Run: `cd dashboard && npm test`
Expected: PASS

- [ ] **Step 7: Commit**

```bash
git add dashboard/src/views/LinkView.tsx dashboard/src/views/LinkView.test.tsx dashboard/src/api.ts dashboard/src/App.tsx
git commit -m "feat(dashboard): add device-link page"
```

**Suggested model:** cheap/haiku (single form, complete spec, no cross-component coordination).
**Human checkpoint:** none.

---

## Task 24: CheckoutView

**Files:**
- Create: `dashboard/src/views/CheckoutView.tsx`, `dashboard/src/views/CheckoutView.test.tsx`
- Modify: `dashboard/src/api.ts` (add `getEligibility`, `createSession`)
- Modify: `dashboard/src/App.tsx` (add `{view === "checkout" && <CheckoutView />}`)

**Interfaces:**
- Produces: `getEligibility(gameId: string): Promise<EligibilityResult[]>`, `createSession(gameId: string, itemIds: string[]): Promise<{id: string}>`, `CheckoutView()`.

- [ ] **Step 1: Add the API functions and types**

```ts
export interface EligibilityResult {
  itemId: string;
  eligible: boolean;
  reason?: string;
}

export async function getEligibility(gameId: string): Promise<EligibilityResult[]> {
  const res = await fetch(`/api/games/${gameId}/eligibility`, { method: "POST", credentials: "include" });
  if (!res.ok) throw new Error(`POST eligibility failed: ${res.status}`);
  return res.json();
}

export async function createSession(gameId: string, itemIds: string[]): Promise<{ id: string }> {
  const res = await fetch("/api/sessions", {
    method: "POST",
    credentials: "include",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ gameId, itemIds }),
  });
  if (!res.ok) {
    const message = await res.text();
    throw new Error(message || `POST sessions failed: ${res.status}`);
  }
  return res.json();
}
```

- [ ] **Step 2: Write the failing test**

```tsx
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import CheckoutView from "./CheckoutView";

describe("CheckoutView", () => {
  beforeEach(() => vi.restoreAllMocks());

  it("lists eligible items and creates a session on selection", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [{ itemId: "item-1", eligible: true }, { itemId: "item-2", eligible: false, reason: "tier too high" }],
        }),
      )
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ id: "session-1" }) }));

    render(<CheckoutView />);

    expect(await screen.findByText("item-1")).toBeInTheDocument();
    expect(screen.getByText(/tier too high/)).toBeInTheDocument();

    await userEvent.click(screen.getByLabelText("item-1"));
    await userEvent.click(screen.getByRole("button", { name: /start checkout/i }));

    expect(await screen.findByText(/checkout started/i)).toBeInTheDocument();
  });
});
```

- [ ] **Step 3: Run to verify failure**

Run: `cd dashboard && npm test -- CheckoutView`
Expected: FAIL

- [ ] **Step 4: Implement**

```tsx
import { useEffect, useState } from "react";
import { getEligibility, createSession, type EligibilityResult } from "../api";

const GAME_ID = "minecraft"; // only game in Phase 1 — see spec Scope

export default function CheckoutView() {
  const [results, setResults] = useState<EligibilityResult[]>([]);
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [status, setStatus] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    getEligibility(GAME_ID)
      .then(setResults)
      .catch((err) => setStatus(err instanceof Error ? err.message : "Failed to load eligibility"))
      .finally(() => setLoading(false));
  }, []);

  function toggle(itemId: string) {
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(itemId)) next.delete(itemId);
      else next.add(itemId);
      return next;
    });
  }

  async function handleCheckout() {
    setStatus(null);
    try {
      await createSession(GAME_ID, Array.from(selected));
      setStatus("Checkout started — claim it in Minecraft.");
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Checkout failed");
    }
  }

  if (loading) return <p>Loading…</p>;

  return (
    <div>
      <h2>Checkout to Minecraft</h2>
      <ul>
        {results.map((r) => (
          <li key={r.itemId}>
            <label htmlFor={r.itemId}>{r.itemId}</label>
            <input
              id={r.itemId}
              aria-label={r.itemId}
              type="checkbox"
              disabled={!r.eligible}
              checked={selected.has(r.itemId)}
              onChange={() => toggle(r.itemId)}
            />
            {!r.eligible && <span> ({r.reason})</span>}
          </li>
        ))}
      </ul>
      <button onClick={handleCheckout} disabled={selected.size === 0}>
        Start Checkout
      </button>
      {status && <p>{status}</p>}
    </div>
  );
}
```

- [ ] **Step 5: Wire into `App.tsx`**

```tsx
import CheckoutView from "./views/CheckoutView";
// ...
{view === "checkout" && <CheckoutView />}
```

- [ ] **Step 6: Run to verify pass**

Run: `cd dashboard && npm test`
Expected: PASS

- [ ] **Step 7: Commit**

```bash
git add dashboard/src/views/CheckoutView.tsx dashboard/src/views/CheckoutView.test.tsx dashboard/src/api.ts dashboard/src/App.tsx
git commit -m "feat(dashboard): add checkout page (eligibility + session creation)"
```

**Suggested model:** standard (state management across eligibility fetch + selection + submission — more coordination than Tasks 22-23).
**Human checkpoint:** none.

---

## Task 25: ShopView

**Files:**
- Create: `dashboard/src/views/ShopView.tsx`, `dashboard/src/views/ShopView.test.tsx`
- Modify: `dashboard/src/api.ts` (add `getShopListing`, `buyShopItem`, `sellShopItem`)
- Modify: `dashboard/src/App.tsx` (add `{view === "shop" && <ShopView />}`)

**Interfaces:**
- Produces: `getShopListing(gameId)`, `buyShopItem(gameId, subcategory, quantity)`, `sellShopItem(gameId, subcategory, quantity)`, `ShopView()`.

- [ ] **Step 1: Add the API functions and types**

```ts
export interface ShopListing {
  category: string;
  subcategory: string;
  sellPrice: number;
  buyPrice: number;
}

export async function getShopListing(gameId: string): Promise<ShopListing[]> {
  const res = await fetch(`/api/shop/${gameId}`, { credentials: "include" });
  if (!res.ok) throw new Error(`GET shop failed: ${res.status}`);
  return res.json();
}

async function shopTransact(path: string, subcategory: string, quantity: number): Promise<void> {
  const res = await fetch(path, {
    method: "POST",
    credentials: "include",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ subcategory, quantity }),
  });
  if (!res.ok) {
    const message = await res.text();
    throw new Error(message || `POST ${path} failed: ${res.status}`);
  }
}

export function buyShopItem(gameId: string, subcategory: string, quantity: number): Promise<void> {
  return shopTransact(`/api/shop/${gameId}/buy`, subcategory, quantity);
}

export function sellShopItem(gameId: string, subcategory: string, quantity: number): Promise<void> {
  return shopTransact(`/api/shop/${gameId}/sell`, subcategory, quantity);
}
```

- [ ] **Step 2: Write the failing test**

```tsx
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import ShopView from "./ShopView";

describe("ShopView", () => {
  beforeEach(() => vi.restoreAllMocks());

  it("lists listings and sells one on click", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => [{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }] }),
      )
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, text: async () => "" }));

    render(<ShopView />);

    expect(await screen.findByText(/Coal/)).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: /sell 1 coal/i }));

    expect(await screen.findByText(/sold/i)).toBeInTheDocument();
  });
});
```

- [ ] **Step 3: Run to verify failure**

Run: `cd dashboard && npm test -- ShopView`
Expected: FAIL

- [ ] **Step 4: Implement**

```tsx
import { useEffect, useState } from "react";
import { getShopListing, buyShopItem, sellShopItem, type ShopListing } from "../api";

const GAME_ID = "minecraft";

export default function ShopView() {
  const [listings, setListings] = useState<ShopListing[]>([]);
  const [status, setStatus] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    getShopListing(GAME_ID)
      .then(setListings)
      .catch((err) => setStatus(err instanceof Error ? err.message : "Failed to load shop"))
      .finally(() => setLoading(false));
  }, []);

  async function handleSell(subcategory: string) {
    try {
      await sellShopItem(GAME_ID, subcategory, 1);
      setStatus(`Sold 1 ${subcategory}`);
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Sell failed");
    }
  }

  async function handleBuy(subcategory: string) {
    try {
      await buyShopItem(GAME_ID, subcategory, 1);
      setStatus(`Bought 1 ${subcategory}`);
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Buy failed");
    }
  }

  if (loading) return <p>Loading…</p>;

  return (
    <div>
      <h2>Minecraft Resource Shop</h2>
      <ul>
        {listings.map((l) => (
          <li key={l.subcategory}>
            {l.subcategory} — sell {l.sellPrice} / buy {l.buyPrice}{" "}
            <button onClick={() => handleSell(l.subcategory)}>Sell 1 {l.subcategory}</button>{" "}
            <button onClick={() => handleBuy(l.subcategory)}>Buy 1 {l.subcategory}</button>
          </li>
        ))}
      </ul>
      {status && <p>{status}</p>}
    </div>
  );
}
```

- [ ] **Step 5: Wire into `App.tsx`**

```tsx
import ShopView from "./views/ShopView";
// ...
{view === "shop" && <ShopView />}
```

- [ ] **Step 6: Run to verify pass**

Run: `cd dashboard && npm test`
Expected: PASS

- [ ] **Step 7: Commit**

```bash
git add dashboard/src/views/ShopView.tsx dashboard/src/views/ShopView.test.tsx dashboard/src/api.ts dashboard/src/App.tsx
git commit -m "feat(dashboard): add resource shop page"
```

**Suggested model:** cheap/haiku (closely mirrors Task 24's already-established fetch/list/button pattern).
**Human checkpoint:** none.

---

## Task 26: CI job for the Fabric mod

**Files:**
- Modify: `.github/workflows/ci.yml`

**Interfaces:**
- None — CI-only change.

- [ ] **Step 1: Add a `minecraft` job**

```yaml
  minecraft:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: 21
      - run: ./gradlew build
        working-directory: adapters/minecraft
```

Add this as a new top-level job alongside the existing `vault` and `dashboard` jobs (same indentation level under `jobs:`).

- [ ] **Step 2: Verify locally**

Run: `cd adapters/minecraft && ./gradlew build` (should already pass if Tasks 14-21 all left the build green — this step is just confirming the exact command CI will run matches what's been verified all along).

- [ ] **Step 3: Commit**

```bash
git add .github/workflows/ci.yml
git commit -m "ci: add Fabric mod build job"
```

Push the branch and confirm the new `minecraft` job actually goes green on GitHub Actions (not just locally) before considering this task done — CI's Ubuntu runner, JDK, and network access to Fabric's Maven can behave differently from a local dev machine.

**Suggested model:** cheap/haiku (small, mechanical YAML addition).
**Human checkpoint:** yes — confirm the GitHub Actions run itself, not just the local build.

---

## Execution notes for subagent-driven-development

- **Worktree:** create an isolated worktree (branch `feat/phase1-minecraft-vault-roundtrip`) before Task 1, per `superpowers:using-git-worktrees` — matches the existing `feat/phase0.5-vault-economy` precedent in this repo.
- **Task order:** 1 → 13 sequentially (each vault-side task builds on the last migration/handler set), then 14 → 21 sequentially (each mod task builds on the last), then 22 → 26 (dashboard + CI can run any time after Task 13, since they only depend on the vault API — safe to interleave with or run in parallel to the mod tasks 14-21 if you want the dashboard ready before the mod's manual-test checkpoints need it).
- **Model tiers** (per each task's own "Suggested model" line, summarized here for a quick dispatch reference):
  - **Cheap/haiku:** Tasks 2 (tier calc), 5 (catalog lookups), 12 (admin shop CRUD), 22 (ItemsView), 23 (LinkView), 25 (ShopView), 26 (CI job).
  - **Standard:** Tasks 3 (adapter token auth), 4 (device link), 6 (admin catalog CRUD), 7 (import endpoint), 11 (shop buy/sell), 13 (contract test), 15 (VaultApiClient), 16 (LinkManager), 20 (Checkout+Shop tabs), 21 (keybind+command), 24 (CheckoutView).
  - **Most capable:** Task 1 (schema — gets everything downstream right or wrong), 8 (eligibility+session create — dupe-risk-adjacent), 9 (heartbeat+reconcile — the anti-dupe backbone), 10 (abandon sweep — concurrency), 14 (Gradle scaffold — toolchain judgment + gates everything after it), 17 (inventory scanner — highest API-uncertainty task in the plan), 18 (VaultScreen shell — establishes the GUI pattern every later tab copies), 19 (My Vault+Import tabs — the import-removal wiring needs real integration judgment).
- **Human-in-the-loop pauses:** Tasks 14, 17, 18, 19, 20, 21 (every Fabric-mod task) each end with a manual test checkpoint — stop and wait for confirmation that `./gradlew runClient` behaves as described before marking the task complete. Task 26 needs a live GitHub Actions confirmation, not just a local build. Tasks 1-13 (vault) and 22-25 (dashboard) are fully automated (`go test` / `vitest`) and need no pause.
- **Fabric-mod uncertainty, and where it actually sits:** Task 14 (Gradle scaffold) carries the toolchain-level risk — the exact Loom dependency-block shape for a mappings-free, unobfuscated 26.2 build is genuinely unverified in this plan and should come from a freshly generated scaffold, not be hand-copied from Task 14's files. Once that's resolved, Task 17 (inventory/enchantment scanning) and its write-direction mirror in Task 20 (claim) carry the next tier of risk — real Minecraft API surface a full version line beyond this plan's confident knowledge. Tasks 18-19, 21's GUI/keybind/command code is comparatively lower-risk (those specific APIs have been stable for years across many version lines), but every Minecraft-API-touching task still gets its own "verify before implementing" step — don't skip it just because the risk is lower, since with real native names now in the jar (no Yarn indirection) that verification is fast: open the class in IntelliJ and read it.
