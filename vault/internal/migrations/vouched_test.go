package migrations

import (
	"testing"

	"github.com/pressly/goose/v3"
)

// Coins spent in the shop or on slots are the vault's own record. Everything
// else that exists, shop-bought items included, counts as a client's.
func TestMigrationBackfillsVouchedBy(t *testing.T) {
	db := openTestDB(t)
	goose.SetBaseFS(embedMigrations)
	if err := goose.SetDialect("sqlite3"); err != nil {
		t.Fatalf("SetDialect: %v", err)
	}
	if err := goose.UpTo(db, "sql", 10); err != nil {
		t.Fatalf("UpTo(10): %v", err)
	}
	exec := func(query string, args ...any) {
		t.Helper()
		if _, err := db.Exec(query, args...); err != nil {
			t.Fatalf("%s: %v", query, err)
		}
	}
	exec(`INSERT INTO players (id, discord_id, username) VALUES ('p', 'd', 'u')`)
	exec(`INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, origin_game, origin_item_id)
		VALUES ('i', 'p', 'Material', 'Coal', 7, 'minecraft', 'shop:Coal')`)
	want := map[string]string{
		"shop_buy": "vault", "slot_purchase": "vault", "shop_sell": "client", "shop_sell_direct": "client",
	}
	for reason := range want {
		exec(`INSERT INTO wallet_transactions (id, player_id, amount, balance_after, reason) VALUES (?, 'p', 1, 1, ?)`, reason, reason)
	}

	if err := goose.UpTo(db, "sql", 11); err != nil {
		t.Fatalf("UpTo(11): %v", err)
	}
	var got string
	if err := db.QueryRow(`SELECT vouched_by FROM canonical_items`).Scan(&got); err != nil || got != "client" {
		t.Errorf("item vouched_by = %q, %v; want client", got, err)
	}
	for reason, w := range want {
		if err := db.QueryRow(`SELECT vouched_by FROM wallet_transactions WHERE reason = ?`, reason).Scan(&got); err != nil || got != w {
			t.Errorf("%s vouched_by = %q, %v; want %s", reason, got, err, w)
		}
	}
	if _, err := db.Exec(`UPDATE canonical_items SET vouched_by = ''`); err == nil {
		t.Error("an item with an empty vouched_by was accepted")
	}

	if err := goose.DownTo(db, "sql", 10); err != nil {
		t.Fatalf("DownTo(10): %v", err)
	}
}
