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
