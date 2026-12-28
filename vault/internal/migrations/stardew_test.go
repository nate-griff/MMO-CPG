package migrations

import (
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/catalog"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

func TestStardewCropsResolveBothWays(t *testing.T) {
	sqlDB := openTestDB(t)
	if err := Run(sqlDB); err != nil {
		t.Fatalf("Run: %v", err)
	}
	q := db.New(sqlDB)
	crops := map[string]string{
		"(O)24": "Parsnip", "(O)190": "Cauliflower", "(O)192": "Potato", "(O)284": "Beetroot",
		"(O)Carrot": "Carrot", "(O)262": "Wheat", "(O)276": "Pumpkin",
	}
	for nativeID, subcategory := range crops {
		forward, err := catalog.ForwardLookup(t.Context(), q, "stardew", nativeID)
		if err != nil || forward.Category != "Material" || forward.Subcategory != subcategory {
			t.Errorf("ForwardLookup(%s) = %s/%s, %v", nativeID, forward.Category, forward.Subcategory, err)
		}
		reverse, err := catalog.ReverseLookup(t.Context(), q, "stardew", "Material", subcategory, "")
		if err != nil || reverse.NativeItemID != nativeID {
			t.Errorf("ReverseLookup(%s) = %q, %v", subcategory, reverse.NativeItemID, err)
		}
	}

	listings, err := q.ListShopListings(t.Context(), "stardew")
	if err != nil || len(listings) != len(crops) {
		t.Fatalf("expected %d listings, got %d (%v)", len(crops), len(listings), err)
	}
	var rules, accepted int
	if err := sqlDB.QueryRow(`SELECT COUNT(*), COALESCE(SUM(category = 'Material' AND allowed = 1), 0)
		FROM import_rules WHERE game_id = 'stardew'`).Scan(&rules, &accepted); err != nil {
		t.Fatalf("import rules: %v", err)
	}
	if rules != 1 || accepted != 1 {
		t.Errorf("expected one rule accepting Material, got %d rules, %d accepting", rules, accepted)
	}
}

// Every type Stardew sells must stay dearer to buy than to sell across games.
func TestStardewPricesOpenNoLoopWithAnotherGame(t *testing.T) {
	sqlDB := openTestDB(t)
	if err := Run(sqlDB); err != nil {
		t.Fatalf("Run: %v", err)
	}
	rows, err := sqlDB.Query(`SELECT subcategory, MIN(buy_price), MAX(sell_price) FROM shop_listings
		WHERE subcategory IN (SELECT subcategory FROM shop_listings WHERE game_id = 'stardew')
		GROUP BY subcategory HAVING MIN(buy_price) <= MAX(sell_price)`)
	if err != nil {
		t.Fatalf("query: %v", err)
	}
	defer rows.Close()
	for rows.Next() {
		var subcategory string
		var buy, sell int64
		if err := rows.Scan(&subcategory, &buy, &sell); err != nil {
			t.Fatalf("scan: %v", err)
		}
		t.Errorf("%s can be bought for %d and sold for %d", subcategory, buy, sell)
	}
	if err := rows.Err(); err != nil {
		t.Fatalf("rows: %v", err)
	}
}
