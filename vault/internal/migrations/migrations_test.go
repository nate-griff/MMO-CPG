package migrations

import (
	"database/sql"
	"embed"
	"encoding/csv"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"testing"

	"github.com/pressly/goose/v3"
	_ "modernc.org/sqlite"
)

// rc1FixtureMigrations holds the ACTUAL migration files as they shipped in
// the v0.1.2-rc.1 release tag (fetched via `git show
// v0.1.2-rc.1:vault/internal/migrations/sql/0000N_*.sql` for N=1..4 and
// checked in verbatim, byte-for-byte -- see
// TestMigrationsUpgradeFromPreExistingDatabaseAppliesShopGuardsAndEconomyExpansion's
// doc comment for why this needs to be a real, independent fixture rather
// than a view onto this package's own sql/ directory). This is used only by
// that one regression test, never by Run().
//
//go:embed testdata/v0.1.2-rc.1/*.sql
var rc1FixtureMigrations embed.FS

// rc2FixtureMigrations is the same idea for the v0.1.2-rc.2 release tag:
// the FIVE migration files exactly as they shipped in that tag (fetched via
// `git show v0.1.2-rc.2:vault/internal/migrations/sql/0000N_*.sql` for
// N=1..5 and checked in verbatim, byte-for-byte). Used by the 00006 tests to
// build a database that is in the state a real rc.2 deployment is in --
// which is the state 00006 has to upgrade -- never by Run().
//
//go:embed testdata/v0.1.2-rc.2/*.sql
var rc2FixtureMigrations embed.FS

// latestVersion is the newest migration's number: what Run() must leave any
// database at.
const latestVersion = 15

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
			_, err := db.Exec(insert, "listing-"+tc.name, tc.name, tc.sellPrice, tc.buyPrice)
			if err == nil {
				t.Fatalf("expected inserting sell_price=%d, buy_price=%d to violate a CHECK constraint, but it succeeded", tc.sellPrice, tc.buyPrice)
			}
			// A bare err != nil check would also pass on an unrelated
			// failure (a missing table, a UNIQUE collision, etc.) without
			// ever exercising the CHECK constraint this test is named
			// after -- so also require the error to actually name the
			// constraint that should have fired.
			msg := strings.ToUpper(err.Error())
			if !strings.Contains(msg, "CHECK") || !strings.Contains(msg, "SELL_PRICE") {
				t.Fatalf("expected a CHECK constraint failure mentioning sell_price, got: %v", err)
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
// 13: 00003_phase1_minecraft.sql (version 3) had already shipped,
// byte-for-byte, in two real release tags (v0.1.2-beta and v0.1.2-rc.1) by
// the time Task 4's shop_listings CHECK constraints and Task 7's 150-item
// economy expansion were added -- but both were originally implemented by
// editing 00003 in place. goose tracks applied migrations by version number
// in goose_db_version with no content hashing, so any database that had
// already migrated through 00003 (version 3) against one of those tags --
// and, in every real deployment, through 00004 (version 4) too, since that
// also shipped before this fix -- would never re-run 00003 again no matter
// how its content changed, silently stranding both changes on every real
// upgrade path forever, with goose.Up exiting 0 and no indication anything
// was wrong.
//
// This test reproduces exactly that scenario using the ACTUAL migration
// files that shipped in v0.1.2-rc.1 (checked in verbatim under
// testdata/v0.1.2-rc.1/, see rc1FixtureMigrations above) rather than this
// package's own sql/ directory. That distinction matters: an earlier
// version of this test built the "simulated upgrade" database via
// goose.UpTo(embedMigrations, "sql", 4) against THIS TREE's own migration
// files. That only resembled a real rc.1 database for as long as this
// tree's 00003 happened to be reverted to its original form -- i.e. after
// the Task 13 fix already landed. Run against the pre-fix code (commit
// c892a1d, where 00003 itself carried the CHECK constraints and economy
// rows and 00005 did not exist), that same self-referential test would
// still have passed, because "this tree's 00003" and "the migration
// UpTo(4) applies" were one and the same file either way -- providing zero
// protection against the exact bug class (editing an already-shipped
// migration in place) it claimed to guard against. Anchoring the "database
// that already migrated through rc.1" side of the comparison to an
// independent, real, historical fixture -- instead of to whatever this
// tree's own files currently say -- is what makes the test actually catch
// a regression instead of just checking the tree against itself.
//
// The test builds the "simulated upgrade" database by running goose
// against that rc.1 fixture (which tops out at version 4), then applies
// this tree's CURRENT full migration set on top via the normal Run(db)
// entry point, the same way a real deployment's startup path would. The
// result must be identical to a completely fresh database run through
// every migration from empty: same row counts, same CHECK constraint
// enforcement, same everything. Against the pre-Task-13 code this fails
// (the simulated-upgrade database is stuck without the CHECK constraints
// or the 150-row expansion, since version 4 in that tree already claims to
// be applied and carries no version 5 to pick up the difference); against
// the fix it passes.
func TestMigrationsUpgradeFromPreExistingDatabaseAppliesShopGuardsAndEconomyExpansion(t *testing.T) {
	// Simulated upgrade: build the starting database from the REAL
	// migration files as they shipped in v0.1.2-rc.1, not this tree's own
	// sql/ directory -- see the doc comment above for why that distinction
	// is the whole point of this test.
	upgraded := openTestDB(t)
	goose.SetBaseFS(rc1FixtureMigrations)
	if err := goose.SetDialect("sqlite3"); err != nil {
		t.Fatalf("SetDialect() failed: %v", err)
	}
	if err := goose.Up(upgraded, "testdata/v0.1.2-rc.1"); err != nil {
		t.Fatalf("applying real v0.1.2-rc.1 migration fixtures failed: %v", err)
	}
	if version, err := goose.GetDBVersion(upgraded); err != nil {
		t.Fatalf("GetDBVersion() after applying rc.1 fixtures failed: %v", err)
	} else if version != 4 {
		t.Fatalf("rc.1 fixture left db at version %d, want 4 (sanity check that testdata/v0.1.2-rc.1 still holds exactly 00001-00004)", version)
	}

	// Now apply THIS TREE's current, full migration set on top of that same
	// database -- goose_db_version already has 1-4 recorded, so this only
	// runs whatever this tree considers newer than version 4. This is
	// exactly what a real deployment's startup path does via Run(); it
	// also resets goose's base FS back to this package's own embedded
	// migrations.
	if err := Run(upgraded); err != nil {
		t.Fatalf("Run() on simulated-upgrade db failed: %v", err)
	}

	// Fresh install: a brand new database run through every migration from
	// empty, for comparison.
	fresh := openTestDB(t)
	if err := Run(fresh); err != nil {
		t.Fatalf("Run() on fresh db failed: %v", err)
	}

	assertPhase1EconomyFinalState(t, upgraded, "simulated upgrade from real v0.1.2-rc.1")
	assertPhase1EconomyFinalState(t, fresh, "fresh install")
}

// ---------------------------------------------------------------------------
// Migration 00006 (#117): reprice the 11 original seed items.
// ---------------------------------------------------------------------------

// seedItemState is the mutable state of one original seed item: its shop
// listing prices (shop_listings) and its catalog tier (game_item_mappings).
type seedItemState struct {
	sell, buy, tier int64
}

// originalSeedItem is one of the 11 Material/BuildingBlock items seeded by
// 00003_phase1_minecraft.sql and repriced by 00006_reprice_original_seed_items.sql.
type originalSeedItem struct {
	csvName      string // item_name in docs/economy/initial-economy-table.csv
	nativeItemID string
	category     string
	subcategory  string

	// The values 00003 shipped (v0.1.2-beta through v0.1.2-rc.2).
	oldSell, oldBuy, oldTier int64
	// The values after 00006: sell/buy straight from the tuned CSV, tier from
	// clamp(floor(2*ln(newSell)), 1, 10).
	newSell, newBuy, newTier int64
}

func (it originalSeedItem) shipped() seedItemState {
	return seedItemState{it.oldSell, it.oldBuy, it.oldTier}
}

func (it originalSeedItem) tuned() seedItemState {
	return seedItemState{it.newSell, it.newBuy, it.newTier}
}

// originalSeedItems is the independent, hand-written expectation for 00006:
// the "old" columns are copied from 00003's INSERT statements, the "new"
// columns from the CSV rows (see TestOriginalSeedItemsMatchTunedEconomyCSV,
// which cross-checks the new columns against the CSV file itself, and
// against the tier formula, so this table cannot drift from either).
var originalSeedItems = []originalSeedItem{
	{"cobblestone", "minecraft:cobblestone", "BuildingBlock", "Cobblestone", 1, 3, 1, 4, 10, 2},
	{"oaklog", "minecraft:oak_log", "Material", "OakLog", 2, 5, 1, 36, 74, 7},
	{"coal", "minecraft:coal", "Material", "Coal", 3, 7, 2, 35, 72, 7},
	{"copperingot", "minecraft:copper_ingot", "Material", "CopperIngot", 4, 9, 2, 51, 104, 7},
	{"redstone", "minecraft:redstone", "Material", "Redstone", 4, 9, 3, 13, 28, 5},
	{"lapislazuli", "minecraft:lapis_lazuli", "Material", "LapisLazuli", 5, 11, 3, 53, 106, 7},
	{"ironingot", "minecraft:iron_ingot", "Material", "IronIngot", 6, 13, 3, 73, 148, 8},
	{"goldingot", "minecraft:gold_ingot", "Material", "GoldIngot", 8, 17, 3, 235, 708, 10},
	{"emerald", "minecraft:emerald", "Material", "Emerald", 15, 30, 5, 220, 660, 10},
	{"diamond", "minecraft:diamond", "Material", "Diamond", 25, 50, 6, 2200, 11000, 10},
	{"netheritescrap", "minecraft:netherite_scrap", "Material", "NetheriteScrap", 60, 110, 8, 4840, 24200, 10},
}

// tierFromSellPrice is the documented base_tier formula from
// 00005_shop_price_guards_and_economy_expansion.sql (and 00006's header):
// clamp(floor(2 * ln(sell_price)), 1, 10).
func tierFromSellPrice(sell int64) int64 {
	tier := int64(math.Floor(2 * math.Log(float64(sell))))
	if tier < 1 {
		return 1
	}
	if tier > 10 {
		return 10
	}
	return tier
}

// applyFixtureMigrations builds a database from a directory of real, shipped
// migration files (one of the embedded rc*FixtureMigrations trees) rather than
// this package's own sql/ directory, and sanity-checks the version it landed
// on so a fixture directory that silently gained or lost a file fails loudly.
func applyFixtureMigrations(t *testing.T, db *sql.DB, fixtures embed.FS, dir string, wantVersion int64) {
	t.Helper()
	goose.SetBaseFS(fixtures)
	if err := goose.SetDialect("sqlite3"); err != nil {
		t.Fatalf("SetDialect() failed: %v", err)
	}
	if err := goose.Up(db, dir); err != nil {
		t.Fatalf("applying real migration fixtures from %s failed: %v", dir, err)
	}
	version, err := goose.GetDBVersion(db)
	if err != nil {
		t.Fatalf("GetDBVersion() after applying %s failed: %v", dir, err)
	}
	if version != wantVersion {
		t.Fatalf("%s left db at version %d, want %d (sanity check that the fixture directory holds exactly the migrations that shipped)", dir, version, wantVersion)
	}
}

func assertDBVersion(t *testing.T, db *sql.DB, label string, want int64) {
	t.Helper()
	got, err := goose.GetDBVersion(db)
	if err != nil {
		t.Fatalf("[%s] GetDBVersion() failed: %v", label, err)
	}
	if got != want {
		t.Errorf("[%s] goose db version = %d, want %d", label, got, want)
	}
}

// readSeedItem reads the item's current shop listing and catalog mapping,
// failing the test if either row is missing or filed under an unexpected
// category.
func readSeedItem(t *testing.T, db *sql.DB, label string, it originalSeedItem) seedItemState {
	t.Helper()
	var s seedItemState

	var listingCategory string
	if err := db.QueryRow(
		`SELECT category, sell_price, buy_price FROM shop_listings WHERE game_id = 'minecraft' AND subcategory = ?`,
		it.subcategory,
	).Scan(&listingCategory, &s.sell, &s.buy); err != nil {
		t.Fatalf("[%s] reading %s shop_listings row: %v", label, it.subcategory, err)
	}
	if listingCategory != it.category {
		t.Errorf("[%s] %s shop_listings category = %q, want %q", label, it.subcategory, listingCategory, it.category)
	}

	var mappingCategory, mappingSubcategory string
	if err := db.QueryRow(
		`SELECT category, subcategory, base_tier FROM game_item_mappings WHERE game_id = 'minecraft' AND native_item_id = ?`,
		it.nativeItemID,
	).Scan(&mappingCategory, &mappingSubcategory, &s.tier); err != nil {
		t.Fatalf("[%s] reading %s game_item_mappings row: %v", label, it.nativeItemID, err)
	}
	if mappingCategory != it.category || mappingSubcategory != it.subcategory {
		t.Errorf("[%s] %s game_item_mappings category/subcategory = %q/%q, want %q/%q",
			label, it.nativeItemID, mappingCategory, mappingSubcategory, it.category, it.subcategory)
	}
	return s
}

// assertSeedItemsAt checks every one of the 11 original seed items against
// the state want() names for it.
func assertSeedItemsAt(t *testing.T, db *sql.DB, label string, want func(originalSeedItem) seedItemState) {
	t.Helper()
	for _, it := range originalSeedItems {
		got := readSeedItem(t, db, label, it)
		if w := want(it); got != w {
			t.Errorf("[%s] %s: sell/buy/tier = %d/%d/%d, want %d/%d/%d",
				label, it.subcategory, got.sell, got.buy, got.tier, w.sell, w.buy, w.tier)
		}
	}
}

// dumpMinecraftCatalog snapshots every minecraft game_item_mappings and
// shop_listings row, minus the random ids, keyed by natural key, so two
// databases (or one database before and after a migration) can be compared
// row for row.
func dumpMinecraftCatalog(t *testing.T, db *sql.DB, label string) map[string]string {
	t.Helper()
	out := map[string]string{}

	rows, err := db.Query(`SELECT native_item_id, category, subcategory, base_tier,
		COALESCE(material, ''), COALESCE(element, ''), COALESCE(max_durability, -1)
		FROM game_item_mappings WHERE game_id = 'minecraft'`)
	if err != nil {
		t.Fatalf("[%s] dumping game_item_mappings: %v", label, err)
	}
	for rows.Next() {
		var nativeID, category, subcategory, material, element string
		var tier, durability int64
		if err := rows.Scan(&nativeID, &category, &subcategory, &tier, &material, &element, &durability); err != nil {
			rows.Close()
			t.Fatalf("[%s] scanning game_item_mappings: %v", label, err)
		}
		out["mapping "+nativeID] = fmt.Sprintf("%s/%s tier=%d material=%q element=%q durability=%d",
			category, subcategory, tier, material, element, durability)
	}
	if err := rows.Err(); err != nil {
		rows.Close()
		t.Fatalf("[%s] iterating game_item_mappings: %v", label, err)
	}
	rows.Close()

	rows, err = db.Query(`SELECT subcategory, category, sell_price, buy_price FROM shop_listings WHERE game_id = 'minecraft'`)
	if err != nil {
		t.Fatalf("[%s] dumping shop_listings: %v", label, err)
	}
	for rows.Next() {
		var subcategory, category string
		var sell, buy int64
		if err := rows.Scan(&subcategory, &category, &sell, &buy); err != nil {
			rows.Close()
			t.Fatalf("[%s] scanning shop_listings: %v", label, err)
		}
		out["listing "+subcategory] = fmt.Sprintf("%s sell=%d buy=%d", category, sell, buy)
	}
	if err := rows.Err(); err != nil {
		rows.Close()
		t.Fatalf("[%s] iterating shop_listings: %v", label, err)
	}
	rows.Close()

	return out
}

// diffCatalogs returns the sorted keys whose value differs between a and b
// (including keys present in only one of them), each annotated with both
// values so a failure message shows what changed.
func diffCatalogs(a, b map[string]string) []string {
	var diffs []string
	for k, av := range a {
		if bv, ok := b[k]; !ok {
			diffs = append(diffs, fmt.Sprintf("%s: only in first (%s)", k, av))
		} else if av != bv {
			diffs = append(diffs, fmt.Sprintf("%s: %s -> %s", k, av, bv))
		}
	}
	for k, bv := range b {
		if _, ok := a[k]; !ok {
			diffs = append(diffs, fmt.Sprintf("%s: only in second (%s)", k, bv))
		}
	}
	sort.Strings(diffs)
	return diffs
}

// expectedRepricedKeys are the dumpMinecraftCatalog keys 00006 is allowed to
// change -- exactly the 11 items' mapping rows and listing rows, nothing else.
func expectedRepricedKeys() []string {
	var keys []string
	for _, it := range originalSeedItems {
		keys = append(keys, "mapping "+it.nativeItemID, "listing "+it.subcategory)
	}
	sort.Strings(keys)
	return keys
}

// TestMigrationsRepriceOriginalSeedItemsOnFreshInstall: a brand new database
// run through every migration from empty lands the 11 original seed items on
// the tuned prices and formula-derived tiers, and the catalog/shop row counts
// are unchanged (00006 only updates rows, never adds or removes any).
func TestMigrationsRepriceOriginalSeedItemsOnFreshInstall(t *testing.T) {
	db := openTestDB(t)
	if err := Run(db); err != nil {
		t.Fatalf("Run() on fresh db failed: %v", err)
	}

	assertDBVersion(t, db, "fresh install", latestVersion)
	assertSeedItemsAt(t, db, "fresh install", originalSeedItem.tuned)
	// Row counts (211 mappings, 161 listings) and the 00005 CHECK constraints.
	assertPhase1EconomyFinalState(t, db, "fresh install")

	// Neighbouring rows must not have been touched: a tool tier from 00003
	// and a 150-item-expansion row from 00005.
	var swordTier int64
	if err := db.QueryRow(`SELECT base_tier FROM game_item_mappings WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:diamond_sword'`).Scan(&swordTier); err != nil {
		t.Fatalf("reading diamond_sword tier: %v", err)
	}
	if swordTier != 7 {
		t.Errorf("minecraft:diamond_sword base_tier = %d, want 7 (00006 must not touch tools)", swordTier)
	}
	var basaltSell, basaltBuy int64
	if err := db.QueryRow(`SELECT sell_price, buy_price FROM shop_listings WHERE game_id = 'minecraft' AND subcategory = 'Basalt'`).Scan(&basaltSell, &basaltBuy); err != nil {
		t.Fatalf("reading Basalt listing: %v", err)
	}
	if basaltSell != 1 || basaltBuy != 4 {
		t.Errorf("Basalt sell/buy = %d/%d, want 1/4 (00006 must not touch the 150 expansion rows)", basaltSell, basaltBuy)
	}
}

// TestMigrationsUpgradeRepricesOriginalSeedItems is the permanent regression
// test for #117 against the bug class this campaign already hit once:
// goose tracks applied migrations by version NUMBER, never by content, so a
// repricing written as an edit to an already-shipped migration (00003 or
// 00005) would land on fresh installs and silently never reach a single real
// deployment. Each starting database here is built from the ACTUAL migration
// files as they shipped in a release tag (testdata/v0.1.2-rc.1 with versions
// 1-4, testdata/v0.1.2-rc.2 with versions 1-5), not from this tree's sql/
// directory, then upgraded to this tree's HEAD via Run(). It must end up on
// exactly the same catalog/shop state as a fresh install.
func TestMigrationsUpgradeRepricesOriginalSeedItems(t *testing.T) {
	fresh := openTestDB(t)
	if err := Run(fresh); err != nil {
		t.Fatalf("Run() on fresh db failed: %v", err)
	}
	freshCatalog := dumpMinecraftCatalog(t, fresh, "fresh install")

	cases := []struct {
		name           string
		fixtures       embed.FS
		dir            string
		fixtureVersion int64
	}{
		{"from real v0.1.2-rc.1", rc1FixtureMigrations, "testdata/v0.1.2-rc.1", 4},
		{"from real v0.1.2-rc.2", rc2FixtureMigrations, "testdata/v0.1.2-rc.2", 5},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			upgraded := openTestDB(t)
			applyFixtureMigrations(t, upgraded, tc.fixtures, tc.dir, tc.fixtureVersion)

			// Precondition, so the test can't pass vacuously: the real
			// shipped database really is on the old, shipped values.
			assertSeedItemsAt(t, upgraded, tc.name+" (before upgrade)", originalSeedItem.shipped)
			before := dumpMinecraftCatalog(t, upgraded, tc.name+" (before upgrade)")

			// Exactly what a real deployment's startup path does.
			if err := Run(upgraded); err != nil {
				t.Fatalf("Run() on db upgraded %s failed: %v", tc.name, err)
			}

			assertDBVersion(t, upgraded, tc.name, latestVersion)
			assertSeedItemsAt(t, upgraded, tc.name, originalSeedItem.tuned)
			assertPhase1EconomyFinalState(t, upgraded, tc.name)

			// Identical to a fresh install, row for row (not just the 11).
			after := dumpMinecraftCatalog(t, upgraded, tc.name)
			if diffs := diffCatalogs(freshCatalog, after); len(diffs) != 0 {
				t.Errorf("db upgraded %s differs from a fresh install in %d row(s):\n%s", tc.name, len(diffs), strings.Join(diffs, "\n"))
			}

			// From rc.2 (which already has all 211 mappings / 161 listings),
			// 00006 must have changed exactly the 11 items' 22 rows.
			if tc.fixtureVersion == 5 {
				var changed []string
				for _, d := range diffCatalogs(before, after) {
					changed = append(changed, strings.SplitN(d, ": ", 2)[0])
				}
				sort.Strings(changed)
				// 00008 also reprices the firework rocket.
				want := append(expectedRepricedKeys(), "listing FireworkRocket", "mapping minecraft:firework_rocket")
				// 00014 raises the Minecraft buy price of the crops Stardew shares.
				want = append(want, "listing Potato", "listing Beetroot", "listing Carrot", "listing Wheat")
				sort.Strings(want)
				if strings.Join(changed, "\n") != strings.Join(want, "\n") {
					t.Errorf("00006 changed rows:\n%s\nwant exactly:\n%s", strings.Join(changed, "\n"), strings.Join(want, "\n"))
				}
			}
		})
	}
}

// TestMigrationsRepriceLeavesAdminCustomizedSeedRowsAlone: 00006's guards
// mean a row an admin has already retuned (through AdminShopHandler.Replace
// or AdminCatalogHandler.Replace) is not silently clobbered when the vault
// upgrades, while every un-customized row still gets repriced.
//
// The guards are per table and per row, not per item: a listing is left
// alone unless BOTH its sell and buy price are still the shipped pair, and
// a mapping is left alone unless its base_tier is still the shipped tier,
// independently of whether the same item's listing was customized. Diamond
// below pins that: its customized listing survives, its untouched tier
// still moves.
func TestMigrationsRepriceLeavesAdminCustomizedSeedRowsAlone(t *testing.T) {
	db := openTestDB(t)
	applyFixtureMigrations(t, db, rc2FixtureMigrations, "testdata/v0.1.2-rc.2", 5)

	mustExec := func(query string, args ...any) {
		t.Helper()
		res, err := db.Exec(query, args...)
		if err != nil {
			t.Fatalf("customizing a row (%s): %v", query, err)
		}
		if n, _ := res.RowsAffected(); n != 1 {
			t.Fatalf("customizing a row (%s) affected %d rows, want 1", query, n)
		}
	}
	// Diamond: the admin retuned the whole shop listing.
	mustExec(`UPDATE shop_listings SET sell_price = 999, buy_price = 1999 WHERE game_id = 'minecraft' AND subcategory = 'Diamond'`)
	// Coal: the admin changed only the sell price, so the listing no longer
	// matches the shipped (3, 7) pair even though buy_price still does.
	mustExec(`UPDATE shop_listings SET sell_price = 4 WHERE game_id = 'minecraft' AND subcategory = 'Coal'`)
	// Cobblestone: the mirror image of Coal -- the admin changed only the buy
	// price, so the listing no longer matches the shipped (1, 3) pair even
	// though sell_price still does. Without this row a guard that dropped the
	// buy_price condition would pass every test.
	mustExec(`UPDATE shop_listings SET buy_price = 5 WHERE game_id = 'minecraft' AND subcategory = 'Cobblestone'`)
	// Emerald: the admin retuned only the catalog tier.
	mustExec(`UPDATE game_item_mappings SET base_tier = 4 WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:emerald'`)

	if err := Run(db); err != nil {
		t.Fatalf("Run() on customized rc.2 db failed: %v", err)
	}
	assertDBVersion(t, db, "customized rc.2 upgrade", latestVersion)

	assertSeedItemsAt(t, db, "customized rc.2 upgrade", func(it originalSeedItem) seedItemState {
		want := it.tuned()
		switch it.subcategory {
		case "Diamond":
			want.sell, want.buy = 999, 1999 // customized listing preserved; tier (untouched) still updated
		case "Coal":
			want.sell, want.buy = 4, it.oldBuy // customized listing preserved; tier (untouched) still updated
		case "Cobblestone":
			want.sell, want.buy = it.oldSell, 5 // customized (buy-only) listing preserved; tier (untouched) still updated
		case "Emerald":
			want.tier = 4 // customized tier preserved; listing (untouched) still updated
		}
		return want
	})
}

// TestMigrationsRepriceDownRestoresShippedValues: Up then Down restores the
// original values, leaving the database exactly as a real rc.2 database
// (row for row), and Up again re-applies cleanly.
func TestMigrationsRepriceDownRestoresShippedValues(t *testing.T) {
	ref := openTestDB(t)
	applyFixtureMigrations(t, ref, rc2FixtureMigrations, "testdata/v0.1.2-rc.2", 5)
	rc2Catalog := dumpMinecraftCatalog(t, ref, "real rc.2 db")

	db := openTestDB(t)
	if err := Run(db); err != nil {
		t.Fatalf("Run() failed: %v", err)
	}
	assertSeedItemsAt(t, db, "after Up", originalSeedItem.tuned)

	goose.SetBaseFS(embedMigrations)
	if err := goose.SetDialect("sqlite3"); err != nil {
		t.Fatalf("SetDialect() failed: %v", err)
	}
	if err := goose.DownTo(db, "sql", 5); err != nil {
		t.Fatalf("goose.DownTo(5) (rolling back 00006) failed: %v", err)
	}
	assertDBVersion(t, db, "after Down", 5)
	assertSeedItemsAt(t, db, "after Down", originalSeedItem.shipped)
	if diffs := diffCatalogs(rc2Catalog, dumpMinecraftCatalog(t, db, "after Down")); len(diffs) != 0 {
		t.Errorf("Up then Down differs from a real rc.2 database in %d row(s):\n%s", len(diffs), strings.Join(diffs, "\n"))
	}

	// And Up again works.
	if err := Run(db); err != nil {
		t.Fatalf("Run() after Down failed: %v", err)
	}
	assertDBVersion(t, db, "after re-Up", latestVersion)
	assertSeedItemsAt(t, db, "after re-Up", originalSeedItem.tuned)
}

// TestMigrationsRepriceDownLeavesAdminCustomizedSeedRowsAlone: Down's guards
// are Up's guards inverted -- a row is only reverted while it is still at the
// value 00006 set, so rolling back never clobbers an admin's later retune
// either. Same per-row independence as the Up test.
func TestMigrationsRepriceDownLeavesAdminCustomizedSeedRowsAlone(t *testing.T) {
	db := openTestDB(t)
	if err := Run(db); err != nil {
		t.Fatalf("Run() failed: %v", err)
	}
	// Preconditions, so a missing 00006 can't pass this test vacuously: with
	// no 00006, goose.DownTo(5) below would roll back nothing, and the
	// customized rows would look "left alone" for the wrong reason.
	assertDBVersion(t, db, "before customized Down", latestVersion)
	assertSeedItemsAt(t, db, "before customized Down", originalSeedItem.tuned)

	mustExec := func(query string) {
		t.Helper()
		res, err := db.Exec(query)
		if err != nil {
			t.Fatalf("customizing a row (%s): %v", query, err)
		}
		if n, _ := res.RowsAffected(); n != 1 {
			t.Fatalf("customizing a row (%s) affected %d rows, want 1", query, n)
		}
	}
	mustExec(`UPDATE shop_listings SET sell_price = 999, buy_price = 1999 WHERE game_id = 'minecraft' AND subcategory = 'Diamond'`)
	// Cobblestone: buy price only, so Down's buy_price guard is exercised on
	// its own (the tuned pair is (4, 10); this leaves sell at 4, buy at 11).
	mustExec(`UPDATE shop_listings SET buy_price = 11 WHERE game_id = 'minecraft' AND subcategory = 'Cobblestone'`)
	mustExec(`UPDATE game_item_mappings SET base_tier = 4 WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:emerald'`)

	goose.SetBaseFS(embedMigrations)
	if err := goose.SetDialect("sqlite3"); err != nil {
		t.Fatalf("SetDialect() failed: %v", err)
	}
	if err := goose.DownTo(db, "sql", 5); err != nil {
		t.Fatalf("goose.DownTo(5) (rolling back 00006) failed: %v", err)
	}
	// Nothing below 00006 was rolled back: version 5, and 00005's 150 expansion
	// rows (161 listings in total) are still there.
	assertDBVersion(t, db, "customized Down", 5)
	var listingCount int
	if err := db.QueryRow(`SELECT COUNT(*) FROM shop_listings WHERE game_id = 'minecraft'`).Scan(&listingCount); err != nil {
		t.Fatalf("counting minecraft shop_listings: %v", err)
	}
	if listingCount != 161 {
		t.Errorf("shop_listings count after rolling back to 00005 = %d, want 161", listingCount)
	}

	assertSeedItemsAt(t, db, "customized Down", func(it originalSeedItem) seedItemState {
		want := it.shipped()
		switch it.subcategory {
		case "Diamond":
			want.sell, want.buy = 999, 1999 // customized listing preserved; tier (untouched) still reverted
		case "Cobblestone":
			want.sell, want.buy = it.newSell, 11 // customized (buy-only) listing preserved; tier (untouched) still reverted
		case "Emerald":
			want.tier = 4 // customized tier preserved; listing (untouched) still reverted
		}
		return want
	})
}

// TestOriginalSeedItemsMatchTunedEconomyCSV cross-checks the migrated values
// against their source of truth: for each of the 11 original seed items, the
// database's final sell/buy must equal that item's row in
// docs/economy/initial-economy-table.csv, and its tier must equal the
// documented formula applied to that CSV sell price. Reading the CSV here
// (rather than embedding the numbers a second time) means an edit to the CSV
// that isn't followed by a new migration -- or a typo in 00006 -- fails this
// test instead of quietly diverging.
func TestOriginalSeedItemsMatchTunedEconomyCSV(t *testing.T) {
	const csvPath = "../../../docs/economy/initial-economy-table.csv"
	f, err := os.Open(csvPath)
	if err != nil {
		t.Fatalf("opening %s: %v", csvPath, err)
	}
	defer f.Close()
	records, err := csv.NewReader(f).ReadAll()
	if err != nil {
		t.Fatalf("parsing %s: %v", csvPath, err)
	}
	if len(records) < 2 {
		t.Fatalf("%s has %d records, want a header plus rows", csvPath, len(records))
	}

	col := map[string]int{}
	for i, name := range records[0] {
		col[strings.TrimSpace(name)] = i
	}
	for _, name := range []string{"item_name", "sell_price", "buy_price"} {
		if _, ok := col[name]; !ok {
			t.Fatalf("%s header %v is missing column %q", csvPath, records[0], name)
		}
	}
	byName := map[string][]string{}
	for _, rec := range records[1:] {
		byName[strings.TrimSpace(rec[col["item_name"]])] = rec
	}

	db := openTestDB(t)
	if err := Run(db); err != nil {
		t.Fatalf("Run() failed: %v", err)
	}

	for _, it := range originalSeedItems {
		rec, ok := byName[it.csvName]
		if !ok {
			t.Errorf("%s has no row for %q", csvPath, it.csvName)
			continue
		}
		sell, err := strconv.ParseInt(strings.TrimSpace(rec[col["sell_price"]]), 10, 64)
		if err != nil {
			t.Errorf("%s: %s sell_price %q is not an integer: %v", csvPath, it.csvName, rec[col["sell_price"]], err)
			continue
		}
		buy, err := strconv.ParseInt(strings.TrimSpace(rec[col["buy_price"]]), 10, 64)
		if err != nil {
			t.Errorf("%s: %s buy_price %q is not an integer: %v", csvPath, it.csvName, rec[col["buy_price"]], err)
			continue
		}

		want := seedItemState{sell: sell, buy: buy, tier: tierFromSellPrice(sell)}
		if got := readSeedItem(t, db, "csv consistency", it); got != want {
			t.Errorf("%s: database sell/buy/tier = %d/%d/%d, want %d/%d/%d (CSV sell/buy, tier = clamp(floor(2*ln(sell)), 1, 10))",
				it.subcategory, got.sell, got.buy, got.tier, want.sell, want.buy, want.tier)
		}
	}
}

// TestMigrationSevenAddsNullableClaimID: a session that already exists when
// 00007 runs must survive it unclaimed, so adapters that predate claims keep
// working on it, and Down must remove the column again.
func TestMigrationSevenAddsNullableClaimID(t *testing.T) {
	db := openTestDB(t)
	goose.SetBaseFS(embedMigrations)
	if err := goose.SetDialect("sqlite3"); err != nil {
		t.Fatalf("SetDialect() failed: %v", err)
	}
	if err := goose.UpTo(db, "sql", 6); err != nil {
		t.Fatalf("UpTo(6) failed: %v", err)
	}
	for _, stmt := range []string{
		`INSERT INTO players (id, discord_id, username) VALUES ('player-1', 'd-1', 'tester')`,
		`INSERT INTO checkout_sessions (id, player_id, game_id) VALUES ('session-1', 'player-1', 'minecraft')`,
	} {
		if _, err := db.Exec(stmt); err != nil {
			t.Fatalf("seeding (%s): %v", stmt, err)
		}
	}

	if err := Run(db); err != nil {
		t.Fatalf("Run() failed: %v", err)
	}
	var claimID sql.NullString
	if err := db.QueryRow(`SELECT claim_id FROM checkout_sessions WHERE id = 'session-1' AND status = 'Active'`).Scan(&claimID); err != nil {
		t.Fatalf("reading claim_id: %v", err)
	}
	if claimID.Valid {
		t.Errorf("claim_id of a pre-existing session = %q, want NULL", claimID.String)
	}

	if err := goose.DownTo(db, "sql", 6); err != nil {
		t.Fatalf("DownTo(6) failed: %v", err)
	}
	if _, err := db.Exec(`SELECT claim_id FROM checkout_sessions`); err == nil {
		t.Error("claim_id still exists after rolling 00007 back")
	}
}
