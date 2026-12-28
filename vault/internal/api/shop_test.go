package api

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"errors"
	"math"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/alexedwards/scs/v2"
	"github.com/nate-griff/MMO-CPG/vault/internal/catalog"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/economy"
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

// findListing returns the entry for subcategory, or nil if the response
// contains no such row -- a t.Fatal in the caller reads better than a nil
// dereference two lines down when a seed changes out from under a test.
func findListing(listings []shopListingResponse, subcategory string) *shopListingResponse {
	for i := range listings {
		if listings[i].Subcategory == subcategory {
			return &listings[i]
		}
	}
	return nil
}

func getShopListings(t *testing.T, router http.Handler) []shopListingResponse {
	t.Helper()
	req := httptest.NewRequest(http.MethodGet, "/api/shop/minecraft", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got []shopListingResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("decoding response %q: %v", rec.Body.String(), err)
	}
	return got
}

// TestShopListIncludesNativeItemIdForAMappedSubcategory is issue #57's core
// addition: the mod's Inventory sell-source mode needs a row's native item
// id to filter the player's inventory scan down to the right item, and this
// is the field that carries it. Coal's Task 1 seed data has a NULL-material
// game_item_mappings row (minecraft:coal), so this exercises the exact
// ReverseLookup call List now makes and pins its result the same way
// TestBuyThenClaimBackResolvesNativeItemID pins the claim-back path's.
func TestShopListIncludesNativeItemIdForAMappedSubcategory(t *testing.T) {
	router, _, _, _ := newTestRouter(t)
	listings := getShopListings(t, router)

	coal := findListing(listings, "Coal")
	if coal == nil {
		t.Fatal("expected a Coal listing in the seeded shop data")
	}
	if coal.NativeItemID != "minecraft:coal" {
		t.Fatalf("expected Coal's native item id to be minecraft:coal, got %q", coal.NativeItemID)
	}
}

// TestShopListOmitsNativeItemIdForAnUnmappedSubcategory covers the
// degrade-gracefully half of the brief: a shop listing whose subcategory the
// catalog has no mapping for (an admin priced something before seeding its
// game_item_mappings row, or edited the catalog out from under it) must
// still come back in the list -- with an empty native item id, not a 500 for
// the whole request. No such row exists in the Task 1 seed (every priced
// subcategory has a matching NULL-material mapping), so this inserts one
// directly to create the gap.
func TestShopListOmitsNativeItemIdForAnUnmappedSubcategory(t *testing.T) {
	router, _, _, sqlDB := newTestRouter(t)
	if _, err := sqlDB.Exec(
		`INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price) VALUES ('extra-listing', 'minecraft', 'Material', 'MysteryOre', 1, 2)`,
	); err != nil {
		t.Fatalf("seeding an unmapped shop listing: %v", err)
	}

	listings := getShopListings(t, router)

	mystery := findListing(listings, "MysteryOre")
	if mystery == nil {
		t.Fatal("expected the unmapped listing to still appear in the list")
	}
	if mystery.NativeItemID != "" {
		t.Fatalf("expected an unmapped subcategory to have an empty native item id, got %q", mystery.NativeItemID)
	}
	// And the rest of the list must be unaffected -- one bad mapping must not
	// take other, perfectly mapped listings down with it.
	coal := findListing(listings, "Coal")
	if coal == nil || coal.NativeItemID != "minecraft:coal" {
		t.Fatalf("expected Coal's listing to be unaffected by MysteryOre's missing mapping, got %+v", coal)
	}
}

func TestSellRequiresStoredItemAndCreditsWallet(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	const insertItem = `INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, stats_json, quantity, origin_game, origin_item_id, tags_json, vault_state)
		VALUES ('item-1', ?, 'Material', 'Coal', 7, '{}', 10, 'minecraft', 'minecraft:coal', '[]', 'Stored')`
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
	if wallet.Balance != 140 { // Coal sell_price 35 (migration 00006's tuned value) * 4
		t.Errorf("expected balance 140, got %d", wallet.Balance)
	}
	item, err := queries.GetCanonicalItemByID(t.Context(), "item-1")
	if err != nil {
		t.Fatalf("GetCanonicalItemByID: %v", err)
	}
	if item.Quantity != 6 {
		t.Errorf("expected remaining quantity 6, got %d", item.Quantity)
	}
}

// ---------------------------------------------------------------------------
// Sell's multi-row draw (issue #67): stacking across Stored rows for a given
// subcategory is conditional (a shop purchase and an import of the same
// subcategory land in separate rows, and imports that differ in any
// stat/tag are separate rows too -- see ListStoredItemsByOwnerAndSubcategory's
// own comment in db/queries.sql), so a player's holdings of a subcategory are
// routinely split across more than one canonical_items row. Sell used to
// resolve the caller's stored item via GetStoredItemByOwnerAndSubcategory
// (:one, ORDER BY created_at LIMIT 1) and require that single row alone to
// cover the whole request, which meant a player who genuinely had enough
// across rows was refused with a misleading "insufficient quantity in
// vault". These tests exercise the fix directly against the DB, not just the
// wallet/status-code surface, so a regression that got the row bookkeeping
// wrong but the total right would still be caught.
// ---------------------------------------------------------------------------

// insertStoredCoalStackAt seeds a Stored Coal row with an explicit quantity
// and created_at, so these tests can pin which row is "oldest" without
// racing SQLite's CURRENT_TIMESTAMP default -- which only has second
// resolution and could tie two rows inserted back-to-back within the same
// test, making ORDER BY created_at's tie-break unspecified. UTC to match
// seedStaleSession's convention in internal/reconcile/abandon_test.go:
// SQLite compares TIMESTAMP columns as text against CURRENT_TIMESTAMP, which
// is always UTC.
func insertStoredCoalStackAt(t *testing.T, sqlDB *sql.DB, id, ownerID string, quantity int64, createdAt time.Time) {
	t.Helper()
	if _, err := sqlDB.Exec(
		`INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, stats_json, quantity, origin_game, origin_item_id, tags_json, vault_state, created_at)
		VALUES (?, ?, 'Material', 'Coal', 7, '{}', ?, 'minecraft', 'minecraft:coal', '[]', 'Stored', ?)`,
		id, ownerID, quantity, createdAt,
	); err != nil {
		t.Fatalf("seeding coal stack %s: %v", id, err)
	}
}

func postSell(t *testing.T, router http.Handler, cookie *http.Cookie, subcategory string, quantity int) *httptest.ResponseRecorder {
	t.Helper()
	body, _ := json.Marshal(map[string]any{"subcategory": subcategory, "quantity": quantity})
	req := httptest.NewRequest(http.MethodPost, "/api/shop/minecraft/sell", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	return rec
}

// TestSellDrawsAcrossMultipleStoredRowsOldestFirst is the issue body's exact
// repro: a player holds Coal split 10/54 across two Stored rows (the older
// row holding 10) and sells 20. The old single-row Sell would see whichever
// row GetStoredItemByOwnerAndSubcategory happened to pick and reject the
// whole request unless that one row alone covered 20. The fix must instead
// draw 10 from the older row (fully consuming and deleting it) and the
// remaining 10 from the newer row, oldest row first -- this asserts on the
// specific rows debited, not just the total quantity math, so a fix that
// drained the wrong row (or the right amount from the wrong place) would
// still fail here even though the wallet total would look correct.
func TestSellDrawsAcrossMultipleStoredRowsOldestFirst(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	cookie := seedSession(t, sessions, player.ID)

	now := time.Now().UTC()
	insertStoredCoalStackAt(t, sqlDB, "item-old", player.ID, 10, now.Add(-time.Hour))
	insertStoredCoalStackAt(t, sqlDB, "item-new", player.ID, 54, now)

	rec := postSell(t, router, cookie, "Coal", 20)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	// The older row (10) is fully consumed by the debit and must be deleted,
	// not left behind at quantity 0.
	if _, err := queries.GetCanonicalItemByID(t.Context(), "item-old"); !errors.Is(err, sql.ErrNoRows) {
		t.Fatalf("expected item-old to be deleted after being fully consumed, got err=%v", err)
	}
	// The remaining 10 needed (20 requested - 10 taken from item-old) comes
	// off the newer row: 54 - 10 = 44.
	newItem := getItem(t, queries, "item-new")
	if newItem.Quantity != 44 {
		t.Fatalf("expected item-new's remaining quantity to be 44, got %d", newItem.Quantity)
	}

	wallet, err := queries.GetWalletByPlayerID(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("GetWalletByPlayerID: %v", err)
	}
	if wallet.Balance != 700 { // Coal sell_price 35 (migration 00006's tuned value) * 20
		t.Errorf("expected balance 700, got %d", wallet.Balance)
	}
}

// TestSellExactlyExhaustsMultipleStoredRows confirms that when a sell
// request's quantity exactly matches the sum across more than one row, every
// fully-consumed row is deleted -- none are left behind at quantity 0, which
// would silently count against the player's vault capacity
// (CountStoredItemsByOwner, used by Buy) for an item they no longer hold.
func TestSellExactlyExhaustsMultipleStoredRows(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	cookie := seedSession(t, sessions, player.ID)

	now := time.Now().UTC()
	insertStoredCoalStackAt(t, sqlDB, "item-a", player.ID, 10, now.Add(-time.Hour))
	insertStoredCoalStackAt(t, sqlDB, "item-b", player.ID, 15, now)

	rec := postSell(t, router, cookie, "Coal", 25)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	if _, err := queries.GetCanonicalItemByID(t.Context(), "item-a"); !errors.Is(err, sql.ErrNoRows) {
		t.Fatalf("expected item-a to be deleted, got err=%v", err)
	}
	if _, err := queries.GetCanonicalItemByID(t.Context(), "item-b"); !errors.Is(err, sql.ErrNoRows) {
		t.Fatalf("expected item-b to be deleted, got err=%v", err)
	}

	wallet, err := queries.GetWalletByPlayerID(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("GetWalletByPlayerID: %v", err)
	}
	if wallet.Balance != 875 { // Coal sell_price 35 (migration 00006's tuned value) * 25
		t.Errorf("expected balance 875, got %d", wallet.Balance)
	}
}

// TestSellRejectsWhenSumAcrossAllRowsIsStillShort confirms the sum-across-rows
// check still rejects a request the vault genuinely can't cover once every
// Stored row for the subcategory is counted -- and that the rejection is
// clean: no row touched, no wallet credit, not even a partial debit of the
// rows that do exist.
func TestSellRejectsWhenSumAcrossAllRowsIsStillShort(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	cookie := seedSession(t, sessions, player.ID)

	now := time.Now().UTC()
	insertStoredCoalStackAt(t, sqlDB, "item-a", player.ID, 10, now.Add(-time.Hour))
	insertStoredCoalStackAt(t, sqlDB, "item-b", player.ID, 5, now)

	rec := postSell(t, router, cookie, "Coal", 20) // sum across both rows is 15, short of 20
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400, got %d: %s", rec.Code, rec.Body.String())
	}

	a := getItem(t, queries, "item-a")
	if a.Quantity != 10 {
		t.Fatalf("expected item-a untouched at quantity 10, got %d", a.Quantity)
	}
	b := getItem(t, queries, "item-b")
	if b.Quantity != 5 {
		t.Fatalf("expected item-b untouched at quantity 5, got %d", b.Quantity)
	}

	wallet, err := queries.GetWalletByPlayerID(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("GetWalletByPlayerID: %v", err)
	}
	if wallet.Balance != 0 {
		t.Fatalf("expected wallet unchanged at 0, got %d", wallet.Balance)
	}
}

func TestBuyDebitsWalletAndMintsItem(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	sqlDB.Exec(`UPDATE wallets SET balance = 1000 WHERE player_id = ?`, player.ID)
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
	if wallet.Balance != 640 { // 1000 - (Coal buy_price 72 (migration 00006's tuned value) * 5)
		t.Errorf("expected balance 640, got %d", wallet.Balance)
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

func TestBuyStackingOverflowIsRejectedNotSilentlyWrapped(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	if _, err := sqlDB.Exec(`UPDATE wallets SET balance = 1000 WHERE player_id = ?`, player.ID); err != nil {
		t.Fatalf("funding wallet: %v", err)
	}
	if _, err := queries.CreateCanonicalItem(t.Context(), db.CreateCanonicalItemParams{
		ID: "item-1", OwnerID: player.ID, Category: "Material", Subcategory: "Coal", Tier: 7,
		StatsJson: "{}", Quantity: math.MaxInt64, OriginGame: "minecraft", OriginItemID: "shop:Coal", TagsJson: "[]",
		VouchedBy: "vault",
	}); err != nil {
		t.Fatalf("CreateCanonicalItem: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	rec := postSessionJSON(t, router, cookie, "/api/shop/minecraft/buy", map[string]any{"subcategory": "Coal", "quantity": 1})
	if rec.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500, got %d: %s", rec.Code, rec.Body.String())
	}
	if quantity := getItem(t, queries, "item-1").Quantity; quantity != math.MaxInt64 {
		t.Errorf("stack quantity = %d, want it untouched", quantity)
	}
	if balance := walletBalance(t, queries, player.ID); balance != 1000 {
		t.Errorf("balance = %d, want 1000", balance)
	}
}

func TestSellSumsLargeStacksWithoutOverflowing(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	now := time.Now().UTC()
	insertStoredCoalStackAt(t, sqlDB, "item-1", player.ID, math.MaxInt64, now.Add(-time.Hour))
	insertStoredCoalStackAt(t, sqlDB, "item-2", player.ID, math.MaxInt64, now)
	cookie := seedSession(t, sessions, player.ID)

	if rec := postSell(t, router, cookie, "Coal", 1); rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	if quantity := getItem(t, queries, "item-1").Quantity; quantity != math.MaxInt64-1 {
		t.Errorf("oldest stack quantity = %d, want one fewer", quantity)
	}
	if quantity := getItem(t, queries, "item-2").Quantity; quantity != math.MaxInt64 {
		t.Errorf("newer stack quantity = %d, want it untouched", quantity)
	}
}

// TestBuyDoesNotStackOntoImportedItemOfSameSubcategory guards the other half
// of the #38 fix: the stacking lookup must not merge a shop purchase into an
// imported item that happens to share a subcategory (and, since issue #79,
// may well share the same catalog-resolved tier too) but carries different
// provenance -- the two rows key on different origin_item_id values
// ("shop:"+subcategory vs. the real native item id), which is what
// GetStoredItemByOwnerAndOrigin actually matches on. Folding them together
// would silently misrepresent the imported row's real provenance for the
// shop-bought units merged into it.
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

// TestBuyRejectsOverflowingQuantityAndLeavesWalletUnchanged is issue #61's
// regression test: listing.BuyPrice * req.Quantity used to overflow int64 to
// a negative cost, which passed the wallet.Balance < cost check trivially
// and was then handed to DebitWallet, whose balance = balance - amount
// arithmetic turns a negative amount into a credit. This asserts on the
// wallet balance itself -- not just the status code -- because a handler
// that returned 400 for the wrong reason (or one that silently clamped the
// quantity and still moved money) would pass a status-code-only check.
func TestBuyRejectsOverflowingQuantityAndLeavesWalletUnchanged(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	sqlDB.Exec(`UPDATE wallets SET balance = 0 WHERE player_id = ?`, player.ID)
	cookie := seedSession(t, sessions, player.ID)

	before := walletBalance(t, queries, player.ID)

	body, _ := json.Marshal(map[string]any{"subcategory": "Coal", "quantity": 1400000000000000000})
	req := httptest.NewRequest(http.MethodPost, "/api/shop/minecraft/buy", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code < 400 || rec.Code >= 500 {
		t.Fatalf("expected a 4xx rejection for an overflowing quantity, got %d: %s", rec.Code, rec.Body.String())
	}
	after := walletBalance(t, queries, player.ID)
	if after != before {
		t.Fatalf("a rejected overflowing buy must not touch the wallet, balance went from %d to %d", before, after)
	}
	items, err := queries.ListItemsByOwner(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("ListItemsByOwner: %v", err)
	}
	if len(items) != 0 {
		t.Fatalf("a rejected overflowing buy must not mint anything, got %d item(s)", len(items))
	}
}

// TestBuyAtMaxTradeQuantitySucceeds is the boundary half of #61's fix: the
// ceiling must reject an absurd quantity without breaking a legitimate
// large-but-reasonable purchase at the ceiling itself (e.g. buying many full
// stacks at once).
func TestBuyAtMaxTradeQuantitySucceeds(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	// Coal buy_price is 72 (migration 00006's tuned value); at the ceiling
	// that's a cost of 720,000, nowhere near int64 overflow, so a wallet this
	// size covers it.
	sqlDB.Exec(`UPDATE wallets SET balance = 1000000 WHERE player_id = ?`, player.ID)
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{"subcategory": "Coal", "quantity": economy.MaxTradeQuantity})
	req := httptest.NewRequest(http.MethodPost, "/api/shop/minecraft/buy", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected a quantity at the ceiling to succeed, got %d: %s", rec.Code, rec.Body.String())
	}

	wallet, err := queries.GetWalletByPlayerID(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("GetWalletByPlayerID: %v", err)
	}
	if wallet.Balance != 1000000-72*economy.MaxTradeQuantity {
		t.Errorf("expected balance %d, got %d", 1000000-72*economy.MaxTradeQuantity, wallet.Balance)
	}
	items, err := queries.ListItemsByOwner(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("ListItemsByOwner: %v", err)
	}
	if len(items) != 1 || items[0].Quantity != economy.MaxTradeQuantity {
		t.Fatalf("expected 1 Coal item at quantity %d, got %+v", economy.MaxTradeQuantity, items)
	}
}

// TestSellRejectsOverflowingPayoutAndLeavesWalletUnchanged is issue #87's
// regression test: unlike Buy and SellDirect, Sell's payout :=
// listing.SellPrice * req.Quantity had no economy.SafeMultiply guard, so an
// admin-settable, unbounded SellPrice (AdminShopHandler.Replace has no
// ceiling of its own) could overflow int64 against a perfectly ordinary,
// legitimately-owned quantity -- no need for the quantity itself to be
// extreme, unlike Buy/SellDirect's overflow tests above. Reproduced
// empirically before the fix: sell_price 6148914691236517206 * quantity 3
// wrapped to 2, and the handler returned 200 with a wrong wallet credit
// instead of rejecting. Asserts on the wallet balance and the stored item's
// quantity, not just the status code, matching
// TestBuyRejectsOverflowingQuantityAndLeavesWalletUnchanged's own reasoning.
func TestSellRejectsOverflowingPayoutAndLeavesWalletUnchanged(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	cookie := seedSession(t, sessions, player.ID)

	if _, err := sqlDB.Exec(
		`INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price) VALUES ('overflow-listing', 'minecraft', 'Material', 'OverflowOre', 6148914691236517206, 9223372036854775807)`,
	); err != nil {
		t.Fatalf("seeding an overflow-priced shop listing: %v", err)
	}
	const insertItem = `INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, stats_json, quantity, origin_game, origin_item_id, tags_json, vault_state)
		VALUES ('item-1', ?, 'Material', 'OverflowOre', 2, '{}', 10, 'minecraft', 'minecraft:overflow_ore', '[]', 'Stored')`
	sqlDB.Exec(insertItem, player.ID)

	rec := postSell(t, router, cookie, "OverflowOre", 3)
	if rec.Code < 400 || rec.Code >= 500 {
		t.Fatalf("expected a 4xx rejection for an overflowing payout, got %d: %s", rec.Code, rec.Body.String())
	}

	if got := walletBalance(t, queries, player.ID); got != 0 {
		t.Fatalf("a rejected overflowing sell must not touch the wallet, got balance %d", got)
	}
	item := getItem(t, queries, "item-1")
	if item.Quantity != 10 {
		t.Fatalf("a rejected overflowing sell must not touch the stored item, got quantity %d", item.Quantity)
	}
}

// TestBuyThenClaimBackResolvesNativeItemID is the brief's explicitly-required
// claim-back check: a shop-bought item is minted with its base tier resolved
// from the catalog (issue #79 -- Coal's seeded game_item_mappings row has
// base_tier 7 since migration 00006, not the old hardcoded placeholder of
// 1), an unset (NULL) Material, and OriginItemID "shop:"+subcategory — the
// latter two are not a real import's provenance data. Task 8's
// checkout/claim flow does not read
// either of those fields to find the native item to spawn; it resolves purely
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
	sqlDB.Exec(`UPDATE wallets SET balance = 1000 WHERE player_id = ?`, player.ID)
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
	if bought.Tier != 7 { // Coal base_tier 7 (migration 00006), resolved via catalog.ReverseLookup
		t.Fatalf("expected shop-bought item tier 7, got %d", bought.Tier)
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

// TestBuyMintsCatalogResolvedTierForANonOneBaseTierItem is issue #79's core
// regression test: Buy used to hardcode Tier: 1 for every purchase regardless
// of what the catalog actually says about that item type. Redstone's seed row
// (minecraft:redstone, category Material, subcategory Redstone) has base_tier
// 5 since migration 00006 (it was 3 in the original Task 1 seed) -- a value
// well away from the old placeholder of 1, and deliberately a mid-scale one:
// unlike the tier-10 items (which sit at ComputeTier's cap and the
// import_rules max_tier), a tier of 5 would also expose a purchase that
// wrongly added a bonus or minted at the rule ceiling.
func TestBuyMintsCatalogResolvedTierForANonOneBaseTierItem(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	// Redstone buy_price is 28 (migration 00006's tuned value), so two units
	// cost 56.
	sqlDB.Exec(`UPDATE wallets SET balance = 1000 WHERE player_id = ?`, player.ID)
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{"subcategory": "Redstone", "quantity": 2})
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
	if bought.Category != "Material" || bought.Subcategory != "Redstone" {
		t.Fatalf("expected Material/Redstone, got %s/%s", bought.Category, bought.Subcategory)
	}
	if bought.Tier != 5 { // Redstone base_tier 5 (migration 00006), resolved via catalog.ReverseLookup
		t.Fatalf("expected shop-bought Redstone tier 5, got %d", bought.Tier)
	}
}

// TestBuyFallsBackToTierOneWhenCatalogMappingMissing covers the tolerant
// degrade-the-value-not-the-purchase half of issue #79's fix: a shop listing
// can exist with no corresponding game_item_mappings row (AdminShopHandler.Replace
// and AdminCatalogHandler.Replace can be edited independently of each other),
// and catalog.ReverseLookup returning catalog.ErrNotFound for it must not
// block the purchase -- it must fall back to the same Tier: 1 placeholder Buy
// always minted before this fix, exactly like List's own tolerant handling of
// the same kind of lookup miss. No such gap exists in the Task 1 seed data, so
// this inserts an unmapped shop_listings row directly, mirroring
// TestShopListOmitsNativeItemIdForAnUnmappedSubcategory's fixture setup.
func TestBuyFallsBackToTierOneWhenCatalogMappingMissing(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	sqlDB.Exec(`UPDATE wallets SET balance = 1000 WHERE player_id = ?`, player.ID)
	if _, err := sqlDB.Exec(
		`INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price) VALUES ('extra-listing', 'minecraft', 'Material', 'MysteryOre', 1, 2)`,
	); err != nil {
		t.Fatalf("seeding an unmapped shop listing: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{"subcategory": "MysteryOre", "quantity": 3})
	req := httptest.NewRequest(http.MethodPost, "/api/shop/minecraft/buy", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected an unmapped subcategory's purchase to still succeed, got %d: %s", rec.Code, rec.Body.String())
	}

	items, err := queries.ListItemsByOwner(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("ListItemsByOwner: %v", err)
	}
	if len(items) != 1 {
		t.Fatalf("expected 1 minted item, got %d", len(items))
	}
	bought := items[0]
	if bought.Subcategory != "MysteryOre" || bought.Quantity != 3 {
		t.Fatalf("expected MysteryOre x3, got %+v", bought)
	}
	if bought.Tier != 1 {
		t.Fatalf("expected the fallback placeholder tier 1 for an unmapped subcategory, got %d", bought.Tier)
	}
}

// ---------------------------------------------------------------------------
// Sell-direct (issue #28's second half): selling straight out of the player's
// game inventory, with no prior Import and therefore no canonical_items row to
// debit. See SellDirect's own doc comment in shop.go for why that is sound.
// ---------------------------------------------------------------------------

// newSellDirectPlayer sets up the one fixture every sell-direct test needs: a
// player with a wallet at zero and a session cookie. No vault capacity and no
// canonical_items row on purpose — the whole point of the endpoint is that it
// needs neither.
func newSellDirectPlayer(t *testing.T, sessions *scs.SessionManager, queries *db.Queries) (db.Player, *http.Cookie) {
	t.Helper()
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	if _, err := queries.CreateWallet(t.Context(), player.ID); err != nil {
		t.Fatalf("CreateWallet: %v", err)
	}
	return player, seedSession(t, sessions, player.ID)
}

func postSellDirect(t *testing.T, router http.Handler, cookie *http.Cookie, body any) *httptest.ResponseRecorder {
	t.Helper()
	raw, err := json.Marshal(body)
	if err != nil {
		t.Fatalf("marshalling request body: %v", err)
	}
	req := httptest.NewRequest(http.MethodPost, "/api/shop/minecraft/sell-direct", bytes.NewReader(raw))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	return rec
}

// countOwnedItems reads canonical_items straight out of the DB rather than via
// ListItemsByOwner, which filters out Consumed rows -- a bug that minted a row
// and immediately marked it Consumed would slip past that query but not past
// this one.
func countOwnedItems(t *testing.T, sqlDB *sql.DB, ownerID string) int {
	t.Helper()
	var count int
	if err := sqlDB.QueryRow(`SELECT COUNT(*) FROM canonical_items WHERE owner_id = ?`, ownerID).Scan(&count); err != nil {
		t.Fatalf("counting canonical_items: %v", err)
	}
	return count
}

func walletBalance(t *testing.T, queries *db.Queries, playerID string) int64 {
	t.Helper()
	wallet, err := queries.GetWalletByPlayerID(t.Context(), playerID)
	if err != nil {
		t.Fatalf("GetWalletByPlayerID: %v", err)
	}
	return wallet.Balance
}

// TestSellDirectCreditsWalletWithoutMintingAnItem is the core of the feature:
// an inventory stack the player never imported still sells, priced by the same
// flat per-subcategory listing Sell uses, and no canonical_items row is
// created on the way through. The row count is asserted explicitly because a
// regression there would be silent -- the wallet would still be right, and the
// player would just start accumulating phantom vault items they never imported.
func TestSellDirectCreditsWalletWithoutMintingAnItem(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, cookie := newSellDirectPlayer(t, sessions, queries)

	rec := postSellDirect(t, router, cookie, map[string]any{"nativeItemId": "minecraft:coal", "quantity": 8})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	var result struct {
		Balance int64 `json:"balance"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &result); err != nil {
		t.Fatalf("decoding response %q: %v", rec.Body.String(), err)
	}
	if result.Balance != 280 { // Coal sell_price 35 (migration 00006's tuned value) * 8
		t.Errorf("expected the response to report balance 280, got %d", result.Balance)
	}
	if got := walletBalance(t, queries, player.ID); got != 280 {
		t.Errorf("expected wallet balance 280, got %d", got)
	}
	if got := countOwnedItems(t, sqlDB, player.ID); got != 0 {
		t.Errorf("selling from inventory must not mint a canonical item, found %d row(s)", got)
	}

	// The reason string is what lets wallet history tell a direct sale apart
	// from a vault-stored one later, so it is worth pinning rather than
	// leaving to the handler's discretion.
	var reason string
	if err := sqlDB.QueryRow(`SELECT reason FROM wallet_transactions WHERE player_id = ?`, player.ID).Scan(&reason); err != nil {
		t.Fatalf("reading the wallet transaction: %v", err)
	}
	if reason != "shop_sell_direct" {
		t.Errorf("expected reason %q, got %q", "shop_sell_direct", reason)
	}
}

// TestSellDirectRejectsUnmappedNativeItemID covers the item the catalog has
// never heard of (a modded item, or vanilla furniture nobody mapped). It must
// be a plain 400 the way Sell/Buy reject an unsellable subcategory, not
// Import's 200-with-a-rejection-list: the mod distinguishes "skip this stack
// and keep going" from "abort the run" purely by status code.
func TestSellDirectRejectsUnmappedNativeItemID(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, cookie := newSellDirectPlayer(t, sessions, queries)

	rec := postSellDirect(t, router, cookie, map[string]any{"nativeItemId": "minecraft:bedrock", "quantity": 4})
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for an unmapped item, got %d: %s", rec.Code, rec.Body.String())
	}
	if got := walletBalance(t, queries, player.ID); got != 0 {
		t.Errorf("a rejected sale must not credit the wallet, got balance %d", got)
	}
	if got := countOwnedItems(t, sqlDB, player.ID); got != 0 {
		t.Errorf("a rejected sale must not mint anything, found %d row(s)", got)
	}
}

// TestSellDirectRejectsMappedItemWithNoShopListing is the other rejection: the
// catalog resolves the item fine, but its subcategory has no price. No fixture
// is seeded for this -- the Task 1 seed data already contains the case, since
// every Weapon/Tool/Armor mapping (minecraft:diamond_sword -> Weapon/Sword
// here) exists in game_item_mappings while shop_listings only prices the
// Material/BuildingBlock subcategories. That is also exactly what a real
// inventory scan hits first: the player is holding a pickaxe.
func TestSellDirectRejectsMappedItemWithNoShopListing(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, cookie := newSellDirectPlayer(t, sessions, queries)

	// Guard the premise rather than assuming it: if a later migration ever
	// prices Swords, this test would otherwise silently stop testing anything.
	mapping, err := catalog.ForwardLookup(t.Context(), queries, "minecraft", "minecraft:diamond_sword")
	if err != nil {
		t.Fatalf("expected minecraft:diamond_sword to be mapped: %v", err)
	}
	if _, err := queries.GetShopListingBySubcategory(t.Context(), db.GetShopListingBySubcategoryParams{
		GameID: "minecraft", Subcategory: mapping.Subcategory,
	}); err == nil {
		t.Fatalf("premise broken: %q now has a shop listing, pick another unlisted subcategory", mapping.Subcategory)
	}

	rec := postSellDirect(t, router, cookie, map[string]any{"nativeItemId": "minecraft:diamond_sword", "quantity": 1})
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for a mapped-but-unpriced item, got %d: %s", rec.Code, rec.Body.String())
	}
	if got := walletBalance(t, queries, player.ID); got != 0 {
		t.Errorf("a rejected sale must not credit the wallet, got balance %d", got)
	}
	if got := countOwnedItems(t, sqlDB, player.ID); got != 0 {
		t.Errorf("a rejected sale must not mint anything, found %d row(s)", got)
	}
}

// TestSellDirectRejectsOverflowingQuantityAndLeavesWalletUnchanged is issue
// #62's regression test: SellDirect has no upper bound on req.Quantity and
// its payout := listing.SellPrice * req.Quantity can overflow int64 the same
// way Buy's cost can, minting currency out of an absurd sell. Asserts on the
// wallet balance itself, mirroring
// TestBuyRejectsOverflowingQuantityAndLeavesWalletUnchanged.
func TestSellDirectRejectsOverflowingQuantityAndLeavesWalletUnchanged(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, cookie := newSellDirectPlayer(t, sessions, queries)

	before := walletBalance(t, queries, player.ID)

	rec := postSellDirect(t, router, cookie, map[string]any{"nativeItemId": "minecraft:netherite_scrap", "quantity": 1000000000000})
	if rec.Code < 400 || rec.Code >= 500 {
		t.Fatalf("expected a 4xx rejection for an overflowing quantity, got %d: %s", rec.Code, rec.Body.String())
	}

	after := walletBalance(t, queries, player.ID)
	if after != before {
		t.Fatalf("a rejected overflowing sell-direct must not touch the wallet, balance went from %d to %d", before, after)
	}
}

// TestSellDirectAtMaxTradeQuantitySucceeds is the boundary half of #62's
// fix: a legitimate large sale at the ceiling must still go through.
func TestSellDirectAtMaxTradeQuantitySucceeds(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, cookie := newSellDirectPlayer(t, sessions, queries)

	rec := postSellDirect(t, router, cookie, map[string]any{"nativeItemId": "minecraft:coal", "quantity": economy.MaxTradeQuantity})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected a quantity at the ceiling to succeed, got %d: %s", rec.Code, rec.Body.String())
	}

	want := 35 * economy.MaxTradeQuantity // Coal sell_price 35 (migration 00006's tuned value)
	if got := walletBalance(t, queries, player.ID); got != want {
		t.Errorf("expected balance %d, got %d", want, got)
	}
}

func TestSellDirectRejectsNonPositiveQuantity(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, cookie := newSellDirectPlayer(t, sessions, queries)

	for _, quantity := range []int64{0, -5} {
		rec := postSellDirect(t, router, cookie, map[string]any{"nativeItemId": "minecraft:coal", "quantity": quantity})
		if rec.Code != http.StatusBadRequest {
			t.Fatalf("expected 400 for quantity %d, got %d: %s", quantity, rec.Code, rec.Body.String())
		}
	}
	if got := walletBalance(t, queries, player.ID); got != 0 {
		t.Errorf("a rejected sale must not credit the wallet, got balance %d", got)
	}
}

// TestSellDirectRequiresAuthentication pins the route into the guarded group:
// it credits a specific player's wallet, so it must sit behind
// RequireAdapterTokenOrSession exactly as buy/sell do, not beside the public
// listing endpoint.
func TestSellDirectRequiresAuthentication(t *testing.T) {
	router, _, _, _ := newTestRouter(t)
	body, _ := json.Marshal(map[string]any{"nativeItemId": "minecraft:coal", "quantity": 1})
	req := httptest.NewRequest(http.MethodPost, "/api/shop/minecraft/sell-direct", bytes.NewReader(body))
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 without a session, got %d: %s", rec.Code, rec.Body.String())
	}
}

// ---------------------------------------------------------------------------
// Issue #75 item 1: boundary/hostile-input coverage across Buy, Sell and
// SellDirect, closing the gaps a whole-branch review found nobody had ever
// driven directly -- #61, #62 and #64 were all found by sending large/extreme
// values at handlers no test had tried that against, and this is the
// "shared hostile-input pass" the issue asked for. Quantity is a signed
// int64 on every one of these request structs (never a uint), so a negative
// value really is reachable on the wire -- worth confirming directly rather
// than assumed from the type alone.
// ---------------------------------------------------------------------------

// TestSellRejectsNonPositiveQuantity mirrors TestSellDirectRejectsNonPositiveQuantity:
// Sell's own `req.Quantity < 1` guard (shop.go) already existed but had never
// been driven with an actual zero or negative quantity before this.
func TestSellRejectsNonPositiveQuantity(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 10); err != nil {
		t.Fatalf("seeding stored coal: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	for _, quantity := range []int{0, -5} {
		rec := postSell(t, router, cookie, "Coal", quantity)
		if rec.Code != http.StatusBadRequest {
			t.Fatalf("expected 400 for quantity %d, got %d: %s", quantity, rec.Code, rec.Body.String())
		}
	}
	if got := walletBalance(t, queries, player.ID); got != 0 {
		t.Errorf("a rejected sale must not credit the wallet, got balance %d", got)
	}
	item := getItem(t, queries, "item-1")
	if item.Quantity != 10 {
		t.Errorf("a rejected sale must not touch the stored item, got quantity %d", item.Quantity)
	}
}

// TestBuyRejectsNonPositiveQuantity is Buy's own zero/negative boundary,
// parallel to TestSellDirectRejectsNonPositiveQuantity and
// TestSellRejectsNonPositiveQuantity above -- Buy's guard (`req.Quantity < 1`)
// existed before this but had never been driven with these exact values.
func TestBuyRejectsNonPositiveQuantity(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	sqlDB.Exec(`UPDATE wallets SET balance = 1000 WHERE player_id = ?`, player.ID)
	cookie := seedSession(t, sessions, player.ID)

	for _, quantity := range []int64{0, -5} {
		body, _ := json.Marshal(map[string]any{"subcategory": "Coal", "quantity": quantity})
		req := httptest.NewRequest(http.MethodPost, "/api/shop/minecraft/buy", bytes.NewReader(body))
		req.AddCookie(cookie)
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, req)
		if rec.Code != http.StatusBadRequest {
			t.Fatalf("expected 400 for quantity %d, got %d: %s", quantity, rec.Code, rec.Body.String())
		}
	}
	if got := walletBalance(t, queries, player.ID); got != 1000 {
		t.Errorf("a rejected purchase must not touch the wallet, got balance %d", got)
	}
	items, err := queries.ListItemsByOwner(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("ListItemsByOwner: %v", err)
	}
	if len(items) != 0 {
		t.Fatalf("a rejected purchase must not mint anything, got %d item(s)", len(items))
	}
}

// TestBuyRejectsQuantityOneOverCeiling is the boundary complement to
// TestBuyAtMaxTradeQuantitySucceeds: the ceiling itself must succeed
// (asserted there) but one quantity past it must be rejected. This is
// distinct from TestBuyRejectsOverflowingQuantityAndLeavesWalletUnchanged,
// which drives a huge, overflow-triggering quantity -- this instead pins the
// exact boundary MaxTradeQuantity itself enforces, nowhere near int64
// overflow on its own.
func TestBuyRejectsQuantityOneOverCeiling(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	sqlDB.Exec(`UPDATE wallets SET balance = 100000000 WHERE player_id = ?`, player.ID)
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{"subcategory": "Coal", "quantity": economy.MaxTradeQuantity + 1})
	req := httptest.NewRequest(http.MethodPost, "/api/shop/minecraft/buy", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for a quantity one past the ceiling, got %d: %s", rec.Code, rec.Body.String())
	}
	if got := walletBalance(t, queries, player.ID); got != 100000000 {
		t.Errorf("a rejected purchase must not touch the wallet, got balance %d", got)
	}
}

// TestSellDirectRejectsQuantityOneOverCeiling mirrors
// TestBuyRejectsQuantityOneOverCeiling for SellDirect, whose own ceiling
// (economy.MaxTradeQuantity) was, before this, only ever tested at the
// boundary itself (TestSellDirectAtMaxTradeQuantitySucceeds) or with a huge
// overflow-triggering value, never at exactly one past the ceiling.
func TestSellDirectRejectsQuantityOneOverCeiling(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, cookie := newSellDirectPlayer(t, sessions, queries)

	rec := postSellDirect(t, router, cookie, map[string]any{"nativeItemId": "minecraft:coal", "quantity": economy.MaxTradeQuantity + 1})
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for a quantity one past the ceiling, got %d: %s", rec.Code, rec.Body.String())
	}
	if got := walletBalance(t, queries, player.ID); got != 0 {
		t.Errorf("a rejected sale must not credit the wallet, got balance %d", got)
	}
}

// ---------------------------------------------------------------------------
// Malformed / wrong-typed JSON bodies across Buy, Sell and SellDirect.
// Each handler's `json.NewDecoder(r.Body).Decode(&req)` was already written
// to fold a decode failure into the same 400 as an invalid quantity, but
// nothing had ever driven that branch directly with a body that fails to
// decode at all, so a future refactor that quietly broke it (e.g. dropped
// the `err != nil` check, or let a decode panic escape instead of erroring)
// would have gone unnoticed.
// ---------------------------------------------------------------------------

// postRawJSON sends rawBody exactly as given, unlike every other helper in
// this file (which builds a body through json.Marshal and so can never
// produce a malformed one) -- necessary here specifically to exercise the
// decode-failure branch itself.
func postRawJSON(t *testing.T, router http.Handler, cookie *http.Cookie, path, rawBody string) *httptest.ResponseRecorder {
	t.Helper()
	req := httptest.NewRequest(http.MethodPost, path, bytes.NewReader([]byte(rawBody)))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	return rec
}

func TestBuySellSellDirectRejectMalformedAndWrongTypedJSONBodies(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	sqlDB.Exec(`UPDATE wallets SET balance = 1000 WHERE player_id = ?`, player.ID)
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 10); err != nil {
		t.Fatalf("seeding stored coal: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	cases := []struct {
		name string
		path string
		body string
	}{
		{"buy/not-json", "/api/shop/minecraft/buy", `not json at all`},
		{"buy/truncated", "/api/shop/minecraft/buy", `{"subcategory":"Coal","quantity":`},
		{"buy/quantity-is-a-string", "/api/shop/minecraft/buy", `{"subcategory":"Coal","quantity":"five"}`},
		{"buy/quantity-is-an-array", "/api/shop/minecraft/buy", `{"subcategory":"Coal","quantity":[1,2,3]}`},
		{"sell/not-json", "/api/shop/minecraft/sell", `not json at all`},
		{"sell/truncated", "/api/shop/minecraft/sell", `{"subcategory":"Coal","quantity":`},
		{"sell/quantity-is-a-string", "/api/shop/minecraft/sell", `{"subcategory":"Coal","quantity":"five"}`},
		{"sell-direct/not-json", "/api/shop/minecraft/sell-direct", `not json at all`},
		{"sell-direct/truncated", "/api/shop/minecraft/sell-direct", `{"nativeItemId":"minecraft:coal","quantity":`},
		{"sell-direct/quantity-is-a-string", "/api/shop/minecraft/sell-direct", `{"nativeItemId":"minecraft:coal","quantity":"five"}`},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			rec := postRawJSON(t, router, cookie, c.path, c.body)
			if rec.Code != http.StatusBadRequest {
				t.Fatalf("expected 400, got %d: %s", rec.Code, rec.Body.String())
			}
		})
	}

	// None of the rejected requests above should have left any trace.
	if got := walletBalance(t, queries, player.ID); got != 1000 {
		t.Errorf("no rejected request should have touched the wallet, got balance %d", got)
	}
	item := getItem(t, queries, "item-1")
	if item.Quantity != 10 {
		t.Errorf("no rejected request should have touched the stored item, got quantity %d", item.Quantity)
	}
}

// ---------------------------------------------------------------------------
// Should-fix #7: Buy and Sell folded any error out of
// GetShopListingBySubcategory -- including a genuine driver/DB failure, not
// just "no such listing" -- into a blanket 400. SellDirect already split this
// correctly with errors.Is(err, sql.ErrNoRows) (see
// TestSellDirectRejectsMappedItemWithNoShopListing's 400 half); these tests
// pin the same split now applied to Buy and Sell, driving both branches:
// an actually-unlisted subcategory still 400s, and dropping shop_listings out
// from under an in-flight lookup -- the same technique
// TestGetSessionReturns500ForGenuineDriverFailure (sessions_test.go) uses for
// checkout_sessions -- now surfaces as 500 rather than a misleading 400.
// ---------------------------------------------------------------------------

func TestBuyRejects400ForUnlistedSubcategoryButReturns500ForGenuineDriverFailure(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	sqlDB.Exec(`UPDATE wallets SET balance = 1000 WHERE player_id = ?`, player.ID)
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{"subcategory": "NoSuchListing", "quantity": 1})
	req := httptest.NewRequest(http.MethodPost, "/api/shop/minecraft/buy", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for an unlisted subcategory, got %d: %s", rec.Code, rec.Body.String())
	}

	if _, err := sqlDB.Exec(`DROP TABLE shop_listings`); err != nil {
		t.Fatalf("dropping shop_listings to simulate a driver failure: %v", err)
	}

	body, _ = json.Marshal(map[string]any{"subcategory": "Coal", "quantity": 1})
	req = httptest.NewRequest(http.MethodPost, "/api/shop/minecraft/buy", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec = httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500 for a genuine driver failure loading the listing, got %d: %s", rec.Code, rec.Body.String())
	}
}

func TestSellRejects400ForUnlistedSubcategoryButReturns500ForGenuineDriverFailure(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 10); err != nil {
		t.Fatalf("seeding stored coal: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	rec := postSell(t, router, cookie, "NoSuchListing", 1)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for an unlisted subcategory, got %d: %s", rec.Code, rec.Body.String())
	}

	if _, err := sqlDB.Exec(`DROP TABLE shop_listings`); err != nil {
		t.Fatalf("dropping shop_listings to simulate a driver failure: %v", err)
	}

	rec = postSell(t, router, cookie, "Coal", 1)
	if rec.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500 for a genuine driver failure loading the listing, got %d: %s", rec.Code, rec.Body.String())
	}
}

// Buying more of a stack the vault already holds takes no slot. A purchase
// that would need a new one is refused and must not touch the wallet.
func TestBuyInAFullVaultOnlyStacks(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 1})
	if _, err := sqlDB.Exec(`UPDATE wallets SET balance = 100000 WHERE player_id = ?`, player.ID); err != nil {
		t.Fatalf("funding wallet: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	buy := func(subcategory string) *httptest.ResponseRecorder {
		return postSessionJSON(t, router, cookie, "/api/shop/minecraft/buy", map[string]any{"subcategory": subcategory, "quantity": 2})
	}

	for i := range 2 {
		if rec := buy("Coal"); rec.Code != http.StatusOK {
			t.Fatalf("coal purchase %d: expected 200, got %d: %s", i+1, rec.Code, rec.Body.String())
		}
	}
	items, err := queries.ListItemsByOwner(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("ListItemsByOwner: %v", err)
	}
	if len(items) != 1 || items[0].Quantity != 4 {
		t.Fatalf("expected one coal stack of 4, got %+v", items)
	}

	before := walletBalance(t, queries, player.ID)
	if rec := buy("Diamond"); rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for a purchase that needs a new slot, got %d: %s", rec.Code, rec.Body.String())
	}
	if after := walletBalance(t, queries, player.ID); after != before {
		t.Errorf("a refused purchase changed the balance from %d to %d", before, after)
	}
	if n := countOwnedItems(t, sqlDB, player.ID); n != 1 {
		t.Errorf("expected no new row, found %d rows", n)
	}
}

// A sale in one game never takes items that came from another.
func TestSellTakesOnlyThisGamesItems(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	cookie := seedSession(t, sessions, player.ID)
	if _, err := sqlDB.Exec(`INSERT INTO canonical_items
		(id, owner_id, category, subcategory, tier, stats_json, quantity, origin_game, origin_item_id, tags_json, vault_state)
		VALUES ('item-1', ?, 'Material', 'Potato', 1, '{}', 5, 'minecraft', 'minecraft:potato', '[]', 'Stored')`, player.ID); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	if _, err := sqlDB.Exec(`INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price)
		VALUES ('listing-stardew', 'stardew', 'Material', 'Potato', 2, 6)`); err != nil {
		t.Fatalf("seeding listing: %v", err)
	}

	rec := postSessionJSON(t, router, cookie, "/api/shop/stardew/sell", map[string]any{"subcategory": "Potato", "quantity": 1})
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400, got %d: %s", rec.Code, rec.Body.String())
	}
	if item := getItem(t, queries, "item-1"); item.Quantity != 5 {
		t.Fatalf("expected the item to be untouched, got quantity %d", item.Quantity)
	}
	if balance := walletBalance(t, queries, player.ID); balance != 0 {
		t.Fatalf("expected nothing paid, got %d", balance)
	}
}
