package migrations

import (
	"database/sql"
	"testing"

	"github.com/pressly/goose/v3"
	_ "modernc.org/sqlite"
)

// Buying paper and gunpowder, crafting three firework rockets and selling them
// back must not make coins.
func TestSeededPricesDoNotPayForCraftingRockets(t *testing.T) {
	db, err := sql.Open("sqlite", ":memory:")
	if err != nil {
		t.Fatalf("open: %v", err)
	}
	defer db.Close()
	db.SetMaxOpenConns(1)
	goose.SetBaseFS(embedMigrations)
	if err := goose.SetDialect("sqlite3"); err != nil {
		t.Fatalf("dialect: %v", err)
	}
	if err := goose.Up(db, "sql"); err != nil {
		t.Fatalf("migrate: %v", err)
	}

	price := func(subcategory, column string) int64 {
		var v int64
		if err := db.QueryRow(`SELECT `+column+` FROM shop_listings WHERE game_id = 'minecraft' AND subcategory = ?`, subcategory).Scan(&v); err != nil {
			t.Fatalf("%s %s: %v", subcategory, column, err)
		}
		return v
	}
	paid := price("Paper", "buy_price") + price("Gunpowder", "buy_price")
	got := 3 * price("FireworkRocket", "sell_price")
	if got > paid {
		t.Errorf("crafting rockets mints coins: pay %d, sell for %d", paid, got)
	}
}
