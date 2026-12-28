package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

func TestAdminShopListReturnsSeededListings(t *testing.T) {
	router, sessions, queries := newTestAdminRouter(t, map[string]struct{}{"discord-admin": {}})
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-admin", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodGet, "/admin/shop/minecraft", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got []struct{ Subcategory string `json:"subcategory"` }
	json.Unmarshal(rec.Body.Bytes(), &got)
	if len(got) == 0 {
		t.Fatal("expected seeded listings, got none")
	}
}

func TestAdminShopReplaceOverwritesRows(t *testing.T) {
	router, sessions, queries := newTestAdminRouter(t, map[string]struct{}{"discord-admin": {}})
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-admin", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal([]map[string]any{
		{"category": "Material", "subcategory": "Custom", "sellPrice": 1, "buyPrice": 2},
	})
	req := httptest.NewRequest(http.MethodPut, "/admin/shop/minecraft", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	listReq := httptest.NewRequest(http.MethodGet, "/admin/shop/minecraft", nil)
	listReq.AddCookie(cookie)
	listRec := httptest.NewRecorder()
	router.ServeHTTP(listRec, listReq)
	var got []struct{ Subcategory string `json:"subcategory"` }
	json.Unmarshal(listRec.Body.Bytes(), &got)
	if len(got) != 1 || got[0].Subcategory != "Custom" {
		t.Fatalf("expected replace to fully overwrite rows, got %+v", got)
	}
}

// TestAdminShopReplaceRejectsNegativePrices is Should-fix #6's API-layer half:
// Replace previously validated only the relative buyPrice > sellPrice
// comparison, which a both-negative pair satisfies (e.g. sellPrice
// -1000000, buyPrice -999999) -- that shape makes api.ShopHandler.Sell debit
// the wallet on a "sale" and api.ShopHandler.Buy credit it on a "purchase",
// neutering the balance pre-check (same shape as issue #87, on the sign axis
// instead of magnitude). "negative sell price with positive buy price" is the
// case that specifically pins the new check: -5 < 10 already satisfies the
// old relative comparison, so only an explicit non-negativity check catches
// it. Each case also confirms Replace's all-or-nothing contract holds for a
// rejection: the seeded listings survive untouched and the bad row is never
// written, matching TestAdminShopReplaceOverwritesRows's fully-overwrites
// counterpart for a successful Replace.
func TestAdminShopReplaceRejectsNegativePrices(t *testing.T) {
	cases := []struct {
		name      string
		sellPrice int
		buyPrice  int
	}{
		{"both negative", -1000000, -999999},
		{"negative sell price with positive buy price", -5, 10},
		{"negative buy price with positive sell price", 5, -1},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			router, sessions, queries := newTestAdminRouter(t, map[string]struct{}{"discord-admin": {}})
			player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-admin", Username: "tester"})
			if err != nil {
				t.Fatalf("CreatePlayer: %v", err)
			}
			cookie := seedSession(t, sessions, player.ID)

			body, _ := json.Marshal([]map[string]any{
				{"category": "Material", "subcategory": "Cursed", "sellPrice": tc.sellPrice, "buyPrice": tc.buyPrice},
			})
			req := httptest.NewRequest(http.MethodPut, "/admin/shop/minecraft", bytes.NewReader(body))
			req.AddCookie(cookie)
			rec := httptest.NewRecorder()
			router.ServeHTTP(rec, req)
			if rec.Code != http.StatusBadRequest {
				t.Fatalf("expected 400 for sellPrice=%d buyPrice=%d, got %d: %s", tc.sellPrice, tc.buyPrice, rec.Code, rec.Body.String())
			}

			listReq := httptest.NewRequest(http.MethodGet, "/admin/shop/minecraft", nil)
			listReq.AddCookie(cookie)
			listRec := httptest.NewRecorder()
			router.ServeHTTP(listRec, listReq)
			if listRec.Code != http.StatusOK {
				t.Fatalf("expected 200 listing after a rejected replace, got %d: %s", listRec.Code, listRec.Body.String())
			}
			var got []struct{ Subcategory string `json:"subcategory"` }
			json.Unmarshal(listRec.Body.Bytes(), &got)
			if len(got) == 0 {
				t.Fatal("expected the seeded listings to survive a rejected Replace, got none")
			}
			for _, l := range got {
				if l.Subcategory == "Cursed" {
					t.Fatal("expected the rejected negative-priced listing to never be written")
				}
			}
		})
	}
}

// Coins are shared between games, so a save is refused when buying in one game
// and selling in another would make coins.
func TestShopSaveRefusesACrossGameLoop(t *testing.T) {
	router, sessions, queries := newTestAdminRouter(t, map[string]struct{}{"discord-admin": {}})
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-admin", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	put := func(gameID string, sellPrice, buyPrice int) *httptest.ResponseRecorder {
		body, _ := json.Marshal([]map[string]any{
			{"category": "Material", "subcategory": "Potato", "sellPrice": sellPrice, "buyPrice": buyPrice},
		})
		req := httptest.NewRequest(http.MethodPut, "/admin/shop/"+gameID, bytes.NewReader(body))
		req.AddCookie(cookie)
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, req)
		return rec
	}

	// Stardew's seeded Potato sells for 16, so Minecraft has to charge more.
	if rec := put("minecraft", 2, 32); rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	cases := []struct {
		name      string
		sellPrice int
		buyPrice  int
		want      int
	}{
		{"sells for what the other game charges", 32, 40, http.StatusBadRequest},
		{"charges what the other game pays", 1, 2, http.StatusBadRequest},
		{"inside the other game's prices", 31, 33, http.StatusOK},
	}
	for _, tc := range cases {
		rec := put("stardew", tc.sellPrice, tc.buyPrice)
		if rec.Code != tc.want {
			t.Fatalf("%s: expected %d, got %d: %s", tc.name, tc.want, rec.Code, rec.Body.String())
		}
		if tc.want == http.StatusBadRequest && !strings.Contains(rec.Body.String(), "Potato") {
			t.Errorf("%s: expected the refusal to name Potato, got %q", tc.name, rec.Body.String())
		}
	}
}
