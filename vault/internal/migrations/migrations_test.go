package migrations

import (
	"database/sql"
	"path/filepath"
	"testing"

	"github.com/pressly/goose/v3"
	_ "modernc.org/sqlite"
)

func openTestDB(t *testing.T) *sql.DB {
	t.Helper()
	path := filepath.Join(t.TempDir(), "test.db")
	db, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	t.Cleanup(func() { db.Close() })
	return db
}

func TestRunAppliesAllTables(t *testing.T) {
	db := openTestDB(t)

	if err := Run(db); err != nil {
		t.Fatalf("Run() failed: %v", err)
	}

	wantTables := []string{"players", "canonical_items", "import_rules", "checkout_sessions", "sessions", "wallets", "wallet_transactions", "vault_capacities", "economy_config"}
	for _, table := range wantTables {
		var name string
		err := db.QueryRow(`SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?`, table).Scan(&name)
		if err != nil {
			t.Errorf("table %q not found after migration: %v", table, err)
		}
	}
}

func TestRunIsIdempotent(t *testing.T) {
	db := openTestDB(t)

	if err := Run(db); err != nil {
		t.Fatalf("first Run() failed: %v", err)
	}
	if err := Run(db); err != nil {
		t.Fatalf("second Run() failed: %v", err)
	}
}

func TestMigrationTwoBackfillsWalletAndCapacityForPreExistingPlayers(t *testing.T) {
	db := openTestDB(t)

	goose.SetBaseFS(embedMigrations)
	if err := goose.SetDialect("sqlite3"); err != nil {
		t.Fatalf("SetDialect() failed: %v", err)
	}

	// Apply only migration 1 (the pre-Phase-0.5 schema), simulating a player
	// that existed before wallets/vault_capacities were introduced.
	if err := goose.UpTo(db, "sql", 1); err != nil {
		t.Fatalf("UpTo(1) failed: %v", err)
	}

	const playerID = "player-preexisting"
	_, err := db.Exec(
		`INSERT INTO players (id, discord_id, username, avatar_url) VALUES (?, ?, ?, ?)`,
		playerID, "discord-1", "olduser", "",
	)
	if err != nil {
		t.Fatalf("inserting pre-existing player: %v", err)
	}

	// Now apply the rest of the migrations, including migration 2's backfill.
	if err := Run(db); err != nil {
		t.Fatalf("Run() failed: %v", err)
	}

	var balance int64
	if err := db.QueryRow(`SELECT balance FROM wallets WHERE player_id = ?`, playerID).Scan(&balance); err != nil {
		t.Fatalf("expected a wallet row for pre-existing player %q: %v", playerID, err)
	}
	if balance != 0 {
		t.Errorf("backfilled wallet balance = %d, want 0", balance)
	}

	var slots int64
	if err := db.QueryRow(`SELECT slots FROM vault_capacities WHERE player_id = ?`, playerID).Scan(&slots); err != nil {
		t.Fatalf("expected a vault_capacities row for pre-existing player %q: %v", playerID, err)
	}

	var startingSlots int64
	if err := db.QueryRow(`SELECT starting_slots FROM economy_config WHERE id = 1`).Scan(&startingSlots); err != nil {
		t.Fatalf("reading seeded economy_config: %v", err)
	}
	if startingSlots != 25 {
		t.Fatalf("sanity check failed: seeded starting_slots = %d, want 25", startingSlots)
	}
	if slots != startingSlots {
		t.Errorf("backfilled vault_capacities.slots = %d, want %d (economy_config.starting_slots)", slots, startingSlots)
	}
}

func TestMigrationsCreatePhase1Tables(t *testing.T) {
	db := openTestDB(t)

	if err := Run(db); err != nil {
		t.Fatalf("running migrations: %v", err)
	}

	for _, table := range []string{"adapter_tokens", "device_links", "game_item_mappings", "shop_listings"} {
		var name string
		err := db.QueryRow(`SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?`, table).Scan(&name)
		if err != nil {
			t.Errorf("table %q not found after migration: %v", table, err)
		}
	}

	var ruleCount int
	if err := db.QueryRow(`SELECT COUNT(*) FROM import_rules WHERE game_id = 'minecraft'`).Scan(&ruleCount); err != nil {
		t.Fatalf("counting minecraft import_rules: %v", err)
	}
	if ruleCount != 5 {
		t.Errorf("expected 5 seeded minecraft import_rules, got %d", ruleCount)
	}
}

// TestMigrationsSeedEconomyExpansion is Task 7 (#95/#96): migration 00005
// (originally added in-place to 00003_phase1_minecraft.sql, then relocated
// -- see 00005_shop_price_guards_and_economy_expansion.sql and Task 13)
// seeds 150 additional Material items from docs/economy/initial-economy-
// table.csv on top of the pre-existing 30 tool/weapon rows, 20 armor rows,
// and 11 material rows. 14 of the CSV's 164 rows are intentionally not
// inserted (11 collide with already-seeded native item IDs, 2 are not real
// vanilla items, 1 is a duplicate legacy name for an item already in the
// CSV) -- see the comment above the INSERT block in
// 00005_shop_price_guards_and_economy_expansion.sql and task-7-report.md
// for the accounting.
func TestMigrationsSeedEconomyExpansion(t *testing.T) {
	db := openTestDB(t)
	if err := Run(db); err != nil {
		t.Fatalf("running migrations: %v", err)
	}

	const preExistingMappings = 30 /* tools+weapons */ + 20 /* armor */ + 11 /* material */
	const wantNewRows = 150

	var mappingCount int
	if err := db.QueryRow(`SELECT COUNT(*) FROM game_item_mappings WHERE game_id = 'minecraft'`).Scan(&mappingCount); err != nil {
		t.Fatalf("counting minecraft game_item_mappings: %v", err)
	}
	if want := preExistingMappings + wantNewRows; mappingCount != want {
		t.Errorf("game_item_mappings count for minecraft = %d, want %d (%d pre-existing + %d new)", mappingCount, want, preExistingMappings, wantNewRows)
	}

	const preExistingListings = 11 /* material shop defaults */
	var listingCount int
	if err := db.QueryRow(`SELECT COUNT(*) FROM shop_listings WHERE game_id = 'minecraft'`).Scan(&listingCount); err != nil {
		t.Fatalf("counting minecraft shop_listings: %v", err)
	}
	if want := preExistingListings + wantNewRows; listingCount != want {
		t.Errorf("shop_listings count for minecraft = %d, want %d (%d pre-existing + %d new)", listingCount, want, preExistingListings, wantNewRows)
	}

	// Of the 11 pre-existing rows in the original "Materials / building
	// blocks" seed block, only 10 are category='Material' -- the first
	// (Cobblestone) is category='BuildingBlock'.
	const preExistingMaterialCategory = 10
	var newMaterialCount int
	if err := db.QueryRow(`SELECT COUNT(*) FROM game_item_mappings WHERE game_id = 'minecraft' AND category = 'Material'`).Scan(&newMaterialCount); err != nil {
		t.Fatalf("counting minecraft Material game_item_mappings: %v", err)
	}
	if want := preExistingMaterialCategory + wantNewRows; newMaterialCount != want {
		t.Errorf("Material game_item_mappings count for minecraft = %d, want %d", newMaterialCount, want)
	}

	// Spot-check a formula extreme: NetheriteBlock (sell_price=159229, the
	// highest in the CSV) must clamp to base_tier 10.
	var netheriteBlockTier int
	if err := db.QueryRow(`SELECT base_tier FROM game_item_mappings WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:netherite_block'`).Scan(&netheriteBlockTier); err != nil {
		t.Fatalf("querying NetheriteBlock base_tier: %v", err)
	}
	if netheriteBlockTier != 10 {
		t.Errorf("NetheriteBlock base_tier = %d, want 10 (clamped ceiling)", netheriteBlockTier)
	}

	// Spot-check the formula floor: Basalt (sell_price=1, tied for lowest
	// in the CSV) must land at base_tier 1.
	var basaltTier int
	if err := db.QueryRow(`SELECT base_tier FROM game_item_mappings WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:basalt'`).Scan(&basaltTier); err != nil {
		t.Fatalf("querying Basalt base_tier: %v", err)
	}
	if basaltTier != 1 {
		t.Errorf("Basalt base_tier = %d, want 1 (clamped floor)", basaltTier)
	}
}

// TestShopListingsRejectsNegativePrices is Should-fix #6: shop_listings only
// used to enforce CHECK (buy_price > sell_price), which a both-negative pair
// satisfies (e.g. sell_price -1000000, buy_price -999999) -- that shape makes
// api.ShopHandler.Sell debit the wallet on a "sale" and api.ShopHandler.Buy
// credit it on a "purchase", neutering the balance pre-check. Migration
// 00005 (originally added in-place to 00003_phase1_minecraft.sql, then
// relocated -- see Task 13) now also enforces CHECK (sell_price >= 0) and
// CHECK (buy_price >= 0), so each of these insert attempts must fail at the
// DB layer even before api.AdminShopHandler.Replace's own validation
// (adminshop_test.go) ever gets a chance to reject them.
func TestShopListingsRejectsNegativePrices(t *testing.T) {
	db := openTestDB(t)
	if err := Run(db); err != nil {
		t.Fatalf("running migrations: %v", err)
	}

	const insert = `INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price) VALUES (?, 'minecraft', 'Material', ?, ?, ?)`
	cases := []struct {
		name      string
		sellPrice int64
		buyPrice  int64
	}{
		{"both negative", -1000000, -999999},
		{"negative sell price only", -1, 5},
		{"negative buy price only", 1, -1},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if _, err := db.Exec(insert, "listing-"+tc.name, tc.name, tc.sellPrice, tc.buyPrice); err == nil {
				t.Fatalf("expected inserting sell_price=%d, buy_price=%d to violate a CHECK constraint, but it succeeded", tc.sellPrice, tc.buyPrice)
			}
		})
	}
}

// assertPhase1EconomyFinalState checks that db has landed at the same final
// Phase 1 economy state a fresh database reaches by running every migration
// from empty: the full item catalog (30 tool/weapon + 20 armor + 11
// original material + 150 expansion = 211 game_item_mappings; 11 original +
// 150 expansion = 161 shop_listings, both scoped to game_id='minecraft')
// and the shop_listings non-negativity CHECK constraints from migration
// 00005. label is used only to identify the database in failure messages.
func assertPhase1EconomyFinalState(t *testing.T, db *sql.DB, label string) {
	t.Helper()

	const wantMappings = 30 /* tools+weapons */ + 20 /* armor */ + 11 /* original material */ + 150 /* expansion */
	var mappingCount int
	if err := db.QueryRow(`SELECT COUNT(*) FROM game_item_mappings WHERE game_id = 'minecraft'`).Scan(&mappingCount); err != nil {
		t.Fatalf("[%s] counting minecraft game_item_mappings: %v", label, err)
	}
	if mappingCount != wantMappings {
		t.Errorf("[%s] game_item_mappings count for minecraft = %d, want %d", label, mappingCount, wantMappings)
	}

	const wantListings = 11 /* original material shop defaults */ + 150 /* expansion */
	var listingCount int
	if err := db.QueryRow(`SELECT COUNT(*) FROM shop_listings WHERE game_id = 'minecraft'`).Scan(&listingCount); err != nil {
		t.Fatalf("[%s] counting minecraft shop_listings: %v", label, err)
	}
	if listingCount != wantListings {
		t.Errorf("[%s] shop_listings count for minecraft = %d, want %d", label, listingCount, wantListings)
	}

	// The non-negativity CHECK constraints (originally Task 4, relocated to
	// migration 00005 by Task 13) must be present and enforced.
	const insertNegative = `INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price) VALUES (?, 'minecraft', 'Material', 'RegressionProbeDoNotPersist', -1, 5)`
	if _, err := db.Exec(insertNegative, "regression-probe-"+label); err == nil {
		t.Errorf("[%s] expected inserting a negative sell_price to violate a CHECK constraint, but it succeeded", label)
	}
}

// TestMigrationsUpgradeFromPreExistingDatabaseAppliesShopGuardsAndEconomyExpansion
// is the permanent regression test for the Critical finding fixed by Task
// 13: 00003_phase1_minecraft.sql had already shipped, byte-for-byte, in two
// real release tags (v0.1.2-beta and v0.1.2-rc.1) by the time Task 4's
// shop_listings CHECK constraints and Task 7's 150-item economy expansion
// were added -- but both were originally implemented by editing 00003 in
// place. goose tracks applied migrations by version number in
// goose_db_version with no content hashing, so any database that had
// already run migrations through version 4 (00003) against one of those
// tags would never re-run it, no matter how its content changed --
// silently stranding both changes on every real upgrade path forever, with
// goose.Up exiting 0 and no indication anything was wrong.
//
// This test reproduces exactly that scenario and proves it is fixed: it
// brings a database through only the original version-4 state via
// goose.UpTo(db, "sql", 4) -- matching what a real rc.1-migrated database
// looks like now that 00003 has been reverted to its original shipped
// content -- and then calls the normal Run(db) entry point, the same way a
// real deployment's startup path would. The result must be identical to a
// completely fresh database run through every migration from empty: same
// row counts, same CHECK constraint enforcement, same everything. Before
// the Task 13 fix (when the constraints and expansion rows lived in
// version 4 itself), this exact test would have failed on the
// simulated-upgrade database while passing on the fresh one -- which is
// precisely how the final whole-branch reviewer caught the bug.
func TestMigrationsUpgradeFromPreExistingDatabaseAppliesShopGuardsAndEconomyExpansion(t *testing.T) {
	// Simulated upgrade: a database that already ran migrations through
	// only the original (now-reverted) version 4, i.e. a stand-in for any
	// real deployment that migrated against v0.1.2-beta or v0.1.2-rc.1.
	upgraded := openTestDB(t)
	goose.SetBaseFS(embedMigrations)
	if err := goose.SetDialect("sqlite3"); err != nil {
		t.Fatalf("SetDialect() failed: %v", err)
	}
	if err := goose.UpTo(upgraded, "sql", 4); err != nil {
		t.Fatalf("UpTo(4) failed: %v", err)
	}
	if err := Run(upgraded); err != nil {
		t.Fatalf("Run() on simulated-upgrade db failed: %v", err)
	}

	// Fresh install: a brand new database run through every migration from
	// empty, for comparison.
	fresh := openTestDB(t)
	if err := Run(fresh); err != nil {
		t.Fatalf("Run() on fresh db failed: %v", err)
	}

	assertPhase1EconomyFinalState(t, upgraded, "simulated upgrade from version 4")
	assertPhase1EconomyFinalState(t, fresh, "fresh install")
}
