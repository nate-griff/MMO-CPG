package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/catalog"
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

// TestBuyTwiceStacksOntoExistingRow guards the stacking fix for issue #38: a
// player buying the same subcategory more than once used to mint a separate
// canonical_items row per purchase, so three purchases of one diamond each
// showed up as three "Diamond x1" rows instead of one "Diamond x3" row.
func TestBuyTwiceStacksOntoExistingRow(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	sqlDB.Exec(`UPDATE wallets SET balance = 1000 WHERE player_id = ?`, player.ID)
	cookie := seedSession(t, sessions, player.ID)

	buy := func(quantity int) *httptest.ResponseRecorder {
		body, _ := json.Marshal(map[string]any{"subcategory": "Coal", "quantity": quantity})
		req := httptest.NewRequest(http.MethodPost, "/api/shop/minecraft/buy", bytes.NewReader(body))
		req.AddCookie(cookie)
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, req)
		return rec
	}

	if rec := buy(5); rec.Code != http.StatusOK {
		t.Fatalf("first buy: expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	if rec := buy(3); rec.Code != http.StatusOK {
		t.Fatalf("second buy: expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	items, err := queries.ListItemsByOwner(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("ListItemsByOwner: %v", err)
	}
	if len(items) != 1 {
		t.Fatalf("expected a single stacked row after two buys, got %d rows: %+v", len(items), items)
	}
	if items[0].Subcategory != "Coal" || items[0].Quantity != 8 {
		t.Fatalf("expected Coal x8 in one row, got %+v", items[0])
	}
}

// TestBuyDoesNotStackOntoImportedItemOfSameSubcategory guards the other half
// of the #38 fix: the stacking lookup must not merge a shop purchase into an
// imported item that happens to share a subcategory but carries different
// provenance (a different tier here, mirroring how a real Minecraft import
// of Coal is tier 2 while a shop purchase is always tier 1) -- doing so would
// silently misrepresent the imported row's tier for the shop-bought units
// folded into it.
func TestBuyDoesNotStackOntoImportedItemOfSameSubcategory(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	sqlDB.Exec(`UPDATE wallets SET balance = 1000 WHERE player_id = ?`, player.ID)
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-imported", player.ID, 10); err != nil {
		t.Fatalf("seeding imported coal: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{"subcategory": "Coal", "quantity": 5})
	req := httptest.NewRequest(http.MethodPost, "/api/shop/minecraft/buy", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	items, err := queries.ListItemsByOwner(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("ListItemsByOwner: %v", err)
	}
	if len(items) != 2 {
		t.Fatalf("expected the shop purchase to stay a separate row from the imported item, got %d rows: %+v", len(items), items)
	}
	imported := getItem(t, queries, "item-imported")
	if imported.Quantity != 10 {
		t.Fatalf("imported row's quantity must be untouched, got %d", imported.Quantity)
	}
}

// TestBuyThenClaimBackResolvesNativeItemID is the brief's explicitly-required
// claim-back check: a shop-bought item is minted with Tier: 1, an unset
// (NULL) Material, and OriginItemID "shop:"+subcategory — none of which are a
// real import's provenance data. Task 8's checkout/claim flow does not read
// any of those fields to find the native item to spawn; it resolves purely
// via catalog.ReverseLookup(gameID, category, subcategory, material), the
// same call loadSessionItems (sessions.go) makes for every checked-out item.
// This test buys a shop item and then drives that exact lookup to confirm it
// resolves against Task 1's seeded game_item_mappings row for Coal
// (minecraft:coal, category Material, subcategory Coal, material NULL) rather
// than trusting the brief's claim by construction.
func TestBuyThenClaimBackResolvesNativeItemID(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	sqlDB.Exec(`UPDATE wallets SET balance = 100 WHERE player_id = ?`, player.ID)
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{"subcategory": "Coal", "quantity": 3})
	req := httptest.NewRequest(http.MethodPost, "/api/shop/minecraft/buy", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	items, err := queries.ListItemsByOwner(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("ListItemsByOwner: %v", err)
	}
	if len(items) != 1 {
		t.Fatalf("expected 1 minted item, got %d", len(items))
	}
	bought := items[0]
	if bought.Category != "Material" || bought.Subcategory != "Coal" {
		t.Fatalf("expected Material/Coal, got %s/%s", bought.Category, bought.Subcategory)
	}
	if bought.Material.Valid {
		t.Fatalf("expected shop-bought item to have a NULL material, got %q", bought.Material.String)
	}
	if bought.Tier != 1 {
		t.Fatalf("expected shop-bought item tier 1, got %d", bought.Tier)
	}
	if bought.OriginItemID != "shop:Coal" {
		t.Fatalf("expected origin item id 'shop:Coal', got %q", bought.OriginItemID)
	}

	// The claim-back check: this is the exact call loadSessionItems makes
	// for every item in a checkout session (sessions.go's Get handler),
	// using the material recorded on the canonical item (here empty/NULL,
	// same as Coal's seeded game_item_mappings row).
	mapping, err := catalog.ReverseLookup(t.Context(), queries, "minecraft", bought.Category, bought.Subcategory, "")
	if err != nil {
		t.Fatalf("ReverseLookup for shop-bought Coal failed: %v", err)
	}
	if mapping.NativeItemID != "minecraft:coal" {
		t.Fatalf("expected native item id 'minecraft:coal', got %q", mapping.NativeItemID)
	}
}
