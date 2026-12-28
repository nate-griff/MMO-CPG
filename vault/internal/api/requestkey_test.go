package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"

	"github.com/alexedwards/scs/v2"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

const testKey = "0b9d6a1c-7f3e-4a55-9a1d-2f6c8e4b7a90"

// newKeyedPlayer is a sell-direct player who also has room in the vault.
func newKeyedPlayer(t *testing.T, sessions *scs.SessionManager, queries *db.Queries) (db.Player, *http.Cookie) {
	t.Helper()
	player, cookie := newSellDirectPlayer(t, sessions, queries)
	if _, err := queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25}); err != nil {
		t.Fatalf("CreateVaultCapacity: %v", err)
	}
	return player, cookie
}

func postKeyed(t *testing.T, router http.Handler, cookie *http.Cookie, path, key string, body any) *httptest.ResponseRecorder {
	t.Helper()
	encoded, err := json.Marshal(body)
	if err != nil {
		t.Fatal(err)
	}
	req := httptest.NewRequest(http.MethodPost, path, bytes.NewReader(encoded))
	if key != "" {
		req.Header.Set(requestKeyHeader, key)
	}
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	return rec
}

func TestRepeatedSellDirectPaysOnce(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, cookie := newSellDirectPlayer(t, sessions, queries)
	body := map[string]any{"nativeItemId": "minecraft:coal", "quantity": 8}

	first := postKeyed(t, router, cookie, "/api/shop/minecraft/sell-direct", testKey, body)
	second := postKeyed(t, router, cookie, "/api/shop/minecraft/sell-direct", testKey, body)

	if first.Code != http.StatusOK || second.Code != http.StatusOK {
		t.Fatalf("expected 200 twice, got %d then %d: %s", first.Code, second.Code, second.Body.String())
	}
	if first.Body.String() != second.Body.String() {
		t.Errorf("the repeat should get the same answer, got %q then %q", first.Body.String(), second.Body.String())
	}
	if got := walletBalance(t, queries, player.ID); got != 280 {
		t.Errorf("expected one payment of 280, got balance %d", got)
	}
}

func TestRepeatedImportMintsOnce(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, cookie := newKeyedPlayer(t, sessions, queries)
	body := map[string]any{"gameId": "minecraft", "items": []map[string]any{{"nativeItemId": "minecraft:coal", "quantity": 8}}}

	first := postKeyed(t, router, cookie, "/api/players/me/items/import", testKey, body)
	second := postKeyed(t, router, cookie, "/api/players/me/items/import", testKey, body)

	if first.Code != http.StatusOK || second.Code != http.StatusOK {
		t.Fatalf("expected 200 twice, got %d then %d: %s", first.Code, second.Code, second.Body.String())
	}
	if first.Body.String() != second.Body.String() {
		t.Errorf("the repeat should get the same answer, got %q then %q", first.Body.String(), second.Body.String())
	}
	var quantity int64
	if err := sqlDB.QueryRow(`SELECT COALESCE(SUM(quantity), 0) FROM canonical_items WHERE owner_id = ?`, player.ID).Scan(&quantity); err != nil {
		t.Fatal(err)
	}
	if quantity != 8 {
		t.Errorf("expected 8 coal in the vault, got %d", quantity)
	}
}

// A refusal changes nothing, so it is not remembered and the same key is judged
// again once the reason has gone.
func TestRefusedImportIsNotRemembered(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, cookie := newKeyedPlayer(t, sessions, queries)
	body := map[string]any{"gameId": "minecraft", "items": []map[string]any{{"nativeItemId": "minecraft:coal", "quantity": 8}}}
	if _, err := sqlDB.Exec(`UPDATE vault_capacities SET slots = 0 WHERE player_id = ?`, player.ID); err != nil {
		t.Fatal(err)
	}
	refused := postKeyed(t, router, cookie, "/api/players/me/items/import", testKey, body)
	if refused.Code != http.StatusOK || !bytes.Contains(refused.Body.Bytes(), []byte("vault full")) {
		t.Fatalf("expected a vault full rejection, got %d: %s", refused.Code, refused.Body.String())
	}
	if _, err := sqlDB.Exec(`UPDATE vault_capacities SET slots = 5 WHERE player_id = ?`, player.ID); err != nil {
		t.Fatal(err)
	}

	accepted := postKeyed(t, router, cookie, "/api/players/me/items/import", testKey, body)

	if accepted.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", accepted.Code, accepted.Body.String())
	}
	if got := countOwnedItems(t, sqlDB, player.ID); got != 1 {
		t.Errorf("expected the item to be in the vault, found %d row(s)", got)
	}
}

func TestRepeatedBuyAndSellActOnce(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, cookie := newKeyedPlayer(t, sessions, queries)
	if rec := postKeyed(t, router, cookie, "/api/shop/minecraft/sell-direct", "", map[string]any{"nativeItemId": "minecraft:diamond", "quantity": 64}); rec.Code != http.StatusOK {
		t.Fatalf("funding the wallet: %d %s", rec.Code, rec.Body.String())
	}
	funded := walletBalance(t, queries, player.ID)
	trade := map[string]any{"subcategory": "Coal", "quantity": 1}

	for i := 0; i < 2; i++ {
		if rec := postKeyed(t, router, cookie, "/api/shop/minecraft/buy", testKey, trade); rec.Code != http.StatusOK {
			t.Fatalf("buy %d: %d %s", i, rec.Code, rec.Body.String())
		}
	}
	afterBuy := walletBalance(t, queries, player.ID)
	sellKey := "5c1f0d92-3b7a-4f0e-8c64-9d2a1e5b6f38"
	for i := 0; i < 2; i++ {
		if rec := postKeyed(t, router, cookie, "/api/shop/minecraft/sell", sellKey, trade); rec.Code != http.StatusOK {
			t.Fatalf("sell %d: %d %s", i, rec.Code, rec.Body.String())
		}
	}

	afterSell := walletBalance(t, queries, player.ID)
	if afterBuy >= funded {
		t.Errorf("expected one purchase to be charged, %d -> %d", funded, afterBuy)
	}
	listings := getShopListings(t, router)
	coal := findListing(listings, "Coal")
	if afterBuy != funded-coal.BuyPrice || afterSell != afterBuy+coal.SellPrice {
		t.Errorf("expected one buy and one sell, balances %d, %d, %d", funded, afterBuy, afterSell)
	}
}

func TestKeyReusedForAnotherRequestOrPlayerIsRefused(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, cookie := newSellDirectPlayer(t, sessions, queries)
	seedPlayer(t, queries, "other-player")
	other := seedSession(t, sessions, "other-player")
	body := map[string]any{"nativeItemId": "minecraft:coal", "quantity": 8}
	path := "/api/shop/minecraft/sell-direct"
	if rec := postKeyed(t, router, cookie, path, testKey, body); rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	different := postKeyed(t, router, cookie, path, testKey, map[string]any{"nativeItemId": "minecraft:coal", "quantity": 9})
	stranger := postKeyed(t, router, other, path, testKey, body)

	if different.Code != http.StatusConflict || stranger.Code != http.StatusConflict {
		t.Errorf("expected 409 and 409, got %d and %d", different.Code, stranger.Code)
	}
	if got := walletBalance(t, queries, player.ID); got != 280 {
		t.Errorf("expected balance 280, got %d", got)
	}
}

func TestMalformedKeyIsRefused(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, cookie := newSellDirectPlayer(t, sessions, queries)

	rec := postKeyed(t, router, cookie, "/api/shop/minecraft/sell-direct", "short", map[string]any{"nativeItemId": "minecraft:coal", "quantity": 8})

	if rec.Code != http.StatusBadRequest {
		t.Errorf("expected 400, got %d", rec.Code)
	}
	if got := walletBalance(t, queries, player.ID); got != 0 {
		t.Errorf("expected nothing paid, got %d", got)
	}
}

func TestSimultaneousCopiesPayOnce(t *testing.T) {
	router, sessions, queries, _ := newMultiConnTestRouter(t)
	player, cookie := newSellDirectPlayer(t, sessions, queries)
	body := map[string]any{"nativeItemId": "minecraft:coal", "quantity": 8}

	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			rec := postKeyed(t, router, cookie, "/api/shop/minecraft/sell-direct", testKey, body)
			if rec.Code != http.StatusOK {
				t.Errorf("expected 200, got %d: %s", rec.Code, rec.Body.String())
			}
		}()
	}
	wg.Wait()

	if got := walletBalance(t, queries, player.ID); got != 280 {
		t.Errorf("expected one payment of 280, got balance %d", got)
	}
}

func TestResponsesAdvertiseRequestKeys(t *testing.T) {
	router, _, _, _ := newTestRouter(t)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/api/shop/minecraft", nil))

	if rec.Header().Get(requestKeysHeader) != "1" {
		t.Errorf("expected the %s header", requestKeysHeader)
	}
}
