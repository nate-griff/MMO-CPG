package migrations

import (
	"database/sql"
	"math"
	"testing"

	"github.com/pressly/goose/v3"
)

func shopPrice(t *testing.T, db *sql.DB, gameID, subcategory string) (sell, buy int64) {
	t.Helper()
	if err := db.QueryRow(`SELECT sell_price, buy_price FROM shop_listings WHERE game_id = ? AND subcategory = ?`,
		gameID, subcategory).Scan(&sell, &buy); err != nil {
		t.Fatalf("%s %s: %v", gameID, subcategory, err)
	}
	return sell, buy
}

// The seeded prices must match the method in docs/economy/crop-pricing.md.
func TestCropPricesFollowGrowTime(t *testing.T) {
	db := openTestDB(t)
	if err := Run(db); err != nil {
		t.Fatalf("Run: %v", err)
	}

	const (
		minecraftFieldHours = 23.89 / 60 // wheat, carrot, potato
		minecraftBeetHours  = 15.36 / 60
		stardewDayHours     = 860.0 / 3600
	)
	// Coins per tile per hour of Minecraft's own field crops. Carrot and potato
	// drop 26/7 on average, and one of them is replanted.
	rate := func(subcategory string, netYield, hours float64) float64 {
		sell, _ := shopPrice(t, db, "minecraft", subcategory)
		return float64(sell) * netYield / hours
	}
	wheat := rate("Wheat", 1, minecraftFieldHours)
	carrot := rate("Carrot", 26.0/7-1, minecraftFieldHours)
	potato := rate("Potato", 26.0/7-1, minecraftFieldHours)
	beetroot := rate("Beetroot", 1, minecraftBeetHours)
	reference := (wheat + carrot + potato + beetroot) / 4

	for _, crop := range []struct {
		subcategory string
		days, yield float64
		rate        float64
	}{
		{"Parsnip", 4, 1, reference},
		{"Cauliflower", 12, 1, reference},
		{"Potato", 6, 1.25, potato},
		{"Beetroot", 6, 1, beetroot},
		{"Carrot", 3, 1, carrot},
		{"Wheat", 4, 1, wheat},
		{"Pumpkin", 13, 1, reference},
	} {
		want := int64(math.Round(crop.rate * crop.days * stardewDayHours / crop.yield))
		// Never below what Minecraft pays for the same crop.
		var floor sql.NullInt64
		if err := db.QueryRow(`SELECT MAX(sell_price) FROM shop_listings WHERE game_id = 'minecraft' AND subcategory = ?`,
			crop.subcategory).Scan(&floor); err != nil {
			t.Fatalf("%s floor: %v", crop.subcategory, err)
		}
		want = max(want, floor.Int64)
		multiple := int64(2)
		if want >= 100 {
			multiple = 3
		}

		sell, buy := shopPrice(t, db, "stardew", crop.subcategory)
		if sell != want || buy != multiple*want {
			t.Errorf("stardew %s = %d/%d, want %d/%d", crop.subcategory, sell, buy, want, multiple*want)
		}
		if floor.Valid {
			if _, mcBuy := shopPrice(t, db, "minecraft", crop.subcategory); mcBuy != multiple*want {
				t.Errorf("minecraft %s buy = %d, want %d", crop.subcategory, mcBuy, multiple*want)
			}
		}
		var tier int64
		if err := db.QueryRow(`SELECT base_tier FROM game_item_mappings WHERE game_id = 'stardew' AND subcategory = ?`,
			crop.subcategory).Scan(&tier); err != nil {
			t.Fatalf("%s tier: %v", crop.subcategory, err)
		}
		if wantTier := min(max(int64(math.Floor(2*math.Log(float64(sell)))), 1), 10); tier != wantTier {
			t.Errorf("stardew %s tier = %d, want %d", crop.subcategory, tier, wantTier)
		}
	}
}

// An upgraded vault keeps a crop's old prices everywhere if an administrator
// touched any listing of it.
func TestCropRepricingLeavesEditedCropsAlone(t *testing.T) {
	db := openTestDB(t)
	goose.SetBaseFS(embedMigrations)
	if err := goose.SetDialect("sqlite3"); err != nil {
		t.Fatalf("dialect: %v", err)
	}
	if err := goose.UpTo(db, "sql", 13); err != nil {
		t.Fatalf("UpTo(13): %v", err)
	}
	for _, edit := range []string{
		`UPDATE shop_listings SET sell_price = 3, buy_price = 9 WHERE game_id = 'minecraft' AND subcategory = 'Potato'`,
		`DELETE FROM shop_listings WHERE game_id = 'stardew' AND subcategory = 'Beetroot'`,
		`UPDATE shop_listings SET buy_price = 7 WHERE game_id = 'stardew' AND subcategory = 'Parsnip'`,
	} {
		if _, err := db.Exec(edit); err != nil {
			t.Fatalf("%s: %v", edit, err)
		}
	}
	if err := Run(db); err != nil {
		t.Fatalf("Run: %v", err)
	}

	check := func(gameID, subcategory string, wantSell, wantBuy int64) {
		t.Helper()
		if sell, buy := shopPrice(t, db, gameID, subcategory); sell != wantSell || buy != wantBuy {
			t.Errorf("%s %s = %d/%d, want %d/%d", gameID, subcategory, sell, buy, wantSell, wantBuy)
		}
	}
	check("minecraft", "Potato", 3, 9)
	check("stardew", "Potato", 2, 6)
	check("minecraft", "Beetroot", 2, 6)
	check("stardew", "Parsnip", 2, 7)
	check("stardew", "Carrot", 15, 30)
	check("minecraft", "Carrot", 3, 30)

	if err := goose.DownTo(db, "sql", 13); err != nil {
		t.Fatalf("DownTo(13): %v", err)
	}
	check("stardew", "Carrot", 3, 8)
	check("minecraft", "Carrot", 3, 8)
	check("minecraft", "Potato", 3, 9)
}
