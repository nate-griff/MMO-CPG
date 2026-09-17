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

// TestMigrationsSeedEconomyExpansion is Task 7 (#95/#96): the migration
// seeds 150 additional Material items from docs/economy/initial-economy-
// table.csv on top of the pre-existing 30 tool/weapon rows, 20 armor rows,
// and 11 material rows. 14 of the CSV's 164 rows are intentionally not
// inserted (11 collide with already-seeded native item IDs, 2 are not real
// vanilla items, 1 is a duplicate legacy name for an item already in the
// CSV) -- see the comment above the INSERT block in
// 00003_phase1_minecraft.sql and task-7-report.md for the accounting.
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
// credit it on a "purchase", neutering the balance pre-check. The migration
// now also enforces CHECK (sell_price >= 0) and CHECK (buy_price >= 0), so
// each of these insert attempts must fail at the DB layer even before
// api.AdminShopHandler.Replace's own validation (adminshop_test.go) ever gets
// a chance to reject them.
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
