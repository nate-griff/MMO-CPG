package api

import (
	"database/sql"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// seedLockedItem gives playerID a Locked stack of 10 coal, by the same
// writes a checkout and an abandon sweep make.
func seedLockedItem(t *testing.T, queries *db.Queries, itemID, playerID string) {
	t.Helper()
	if _, err := queries.CreateCanonicalItem(t.Context(), db.CreateCanonicalItemParams{
		ID: itemID, OwnerID: playerID, Category: "Material", Subcategory: "Coal", Tier: 7,
		StatsJson: "{}", Quantity: 10, OriginGame: "minecraft", OriginItemID: "minecraft:coal", TagsJson: "[]",
		VouchedBy: "client",
	}); err != nil {
		t.Fatalf("CreateCanonicalItem: %v", err)
	}
	if _, err := queries.UpdateCanonicalItemCheckedOut(t.Context(), db.UpdateCanonicalItemCheckedOutParams{
		ID: itemID, GameID: sql.NullString{String: "minecraft", Valid: true}, SessionID: sql.NullString{String: "session-1", Valid: true},
	}); err != nil {
		t.Fatalf("UpdateCanonicalItemCheckedOut: %v", err)
	}
	if _, err := queries.MarkCanonicalItemLocked(t.Context(), itemID); err != nil {
		t.Fatalf("MarkCanonicalItemLocked: %v", err)
	}
}

func getPath(router http.Handler, cookie *http.Cookie, path string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(http.MethodGet, path, nil)
	if cookie != nil {
		req.AddCookie(cookie)
	}
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	return rec
}

// newLockedItemsFixture has an admin (player-1) and a regular player
// (player-2) who owns the Locked item-1 and the Stored item-2.
func newLockedItemsFixture(t *testing.T) (router http.Handler, queries *db.Queries, admin, regular *http.Cookie) {
	t.Helper()
	router, sessions, queries := newTestAdminRouter(t, map[string]struct{}{"discord-admin": {}})
	for _, p := range []db.CreatePlayerParams{
		{ID: "player-1", DiscordID: "discord-admin", Username: "boss"},
		{ID: "player-2", DiscordID: "discord-regular", Username: "miner"},
	} {
		if _, err := queries.CreatePlayer(t.Context(), p); err != nil {
			t.Fatalf("CreatePlayer: %v", err)
		}
	}
	seedLockedItem(t, queries, "item-1", "player-2")
	if _, err := queries.CreateCanonicalItem(t.Context(), db.CreateCanonicalItemParams{
		ID: "item-2", OwnerID: "player-2", Category: "Material", Subcategory: "Coal", Tier: 7,
		StatsJson: "{}", Quantity: 1, OriginGame: "minecraft", OriginItemID: "minecraft:coal", TagsJson: "[]",
		VouchedBy: "client",
	}); err != nil {
		t.Fatalf("CreateCanonicalItem: %v", err)
	}
	return router, queries, seedSession(t, sessions, "player-1"), seedSession(t, sessions, "player-2")
}

func TestAdminLockedItemsListsOnlyLockedItems(t *testing.T) {
	router, _, admin, _ := newLockedItemsFixture(t)
	rec := getPath(router, admin, "/admin/locked-items")
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got []lockedItemResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("decoding %q: %v", rec.Body.String(), err)
	}
	want := lockedItemResponse{
		ID: "item-1", OwnerID: "player-2", OwnerUsername: "miner", Category: "Material", Subcategory: "Coal",
		Quantity: 10, OriginGame: "minecraft", SessionID: "session-1",
	}
	if len(got) != 1 || got[0] != want {
		t.Fatalf("got %+v, want exactly %+v", got, want)
	}
}

func TestAdminResolveLockedItem(t *testing.T) {
	for action, wantState := range map[string]string{"return": "Stored", "discard": "Consumed"} {
		t.Run(action, func(t *testing.T) {
			router, queries, admin, _ := newLockedItemsFixture(t)
			const path = "/admin/locked-items/item-1/resolve"
			body := map[string]any{"action": action}
			if rec := postSessionJSON(t, router, admin, path, body); rec.Code != http.StatusOK {
				t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
			}
			item := getItem(t, queries, "item-1")
			if item.VaultState != wantState || item.Quantity != 10 {
				t.Errorf("state=%s qty=%d, want %s 10", item.VaultState, item.Quantity, wantState)
			}
			if item.CheckedOutToGameID.Valid || item.CheckedOutToSessionID.Valid {
				t.Errorf("checkout fields not cleared: %+v %+v", item.CheckedOutToGameID, item.CheckedOutToSessionID)
			}
			if body := getPath(router, admin, "/admin/locked-items").Body.String(); strings.TrimSpace(body) != "[]" {
				t.Errorf("resolved item still listed: %s", body)
			}

			// A second decision, even a different one, must not apply.
			for _, again := range []string{"return", "discard"} {
				if rec := postSessionJSON(t, router, admin, path, map[string]any{"action": again}); rec.Code != http.StatusConflict {
					t.Errorf("resolving again with %s: expected 409, got %d", again, rec.Code)
				}
			}
			if state := getItem(t, queries, "item-1").VaultState; state != wantState {
				t.Errorf("state after a second resolve = %s, want %s", state, wantState)
			}
		})
	}
}

func TestAdminReturningAnEmptyLockedItemConsumesIt(t *testing.T) {
	router, queries, admin, _ := newLockedItemsFixture(t)
	if _, err := queries.UpdateCanonicalItemQuantity(t.Context(), db.UpdateCanonicalItemQuantityParams{ID: "item-1", Quantity: 0}); err != nil {
		t.Fatalf("UpdateCanonicalItemQuantity: %v", err)
	}
	rec := postSessionJSON(t, router, admin, "/admin/locked-items/item-1/resolve", map[string]any{"action": "return"})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	if item := getItem(t, queries, "item-1"); item.VaultState != "Consumed" {
		t.Errorf("state = %s, want Consumed", item.VaultState)
	}
}

func TestAdminResolveLockedItemRejectsBadRequests(t *testing.T) {
	router, queries, admin, _ := newLockedItemsFixture(t)
	cases := []struct {
		name, itemID string
		body         any
		want         int
	}{
		{"unknown action", "item-1", map[string]any{"action": "unlock"}, http.StatusBadRequest},
		{"no action", "item-1", map[string]any{}, http.StatusBadRequest},
		{"not an object", "item-1", "return", http.StatusBadRequest},
		{"missing item", "no-such-item", map[string]any{"action": "return"}, http.StatusNotFound},
		{"item not locked", "item-2", map[string]any{"action": "discard"}, http.StatusConflict},
	}
	for _, tc := range cases {
		if rec := postSessionJSON(t, router, admin, "/admin/locked-items/"+tc.itemID+"/resolve", tc.body); rec.Code != tc.want {
			t.Errorf("%s: expected %d, got %d: %s", tc.name, tc.want, rec.Code, rec.Body.String())
		}
	}
	if s1, s2 := getItem(t, queries, "item-1").VaultState, getItem(t, queries, "item-2").VaultState; s1 != "Locked" || s2 != "Stored" {
		t.Errorf("a rejected request changed an item: item-1=%s item-2=%s", s1, s2)
	}
}

func TestAdminLockedItemsRefuseNonAdmins(t *testing.T) {
	router, queries, _, regular := newLockedItemsFixture(t)
	if rec := getPath(router, nil, "/admin/locked-items"); rec.Code != http.StatusUnauthorized {
		t.Errorf("list without a session: expected 401, got %d", rec.Code)
	}
	if rec := getPath(router, regular, "/admin/locked-items"); rec.Code != http.StatusForbidden {
		t.Errorf("list as a non-admin: expected 403, got %d", rec.Code)
	}
	// The item's own owner, not an admin, asking for it back.
	rec := postSessionJSON(t, router, regular, "/admin/locked-items/item-1/resolve", map[string]any{"action": "return"})
	if rec.Code != http.StatusForbidden {
		t.Errorf("resolve as a non-admin: expected 403, got %d", rec.Code)
	}
	if state := getItem(t, queries, "item-1").VaultState; state != "Locked" {
		t.Errorf("item state = %s, want Locked", state)
	}
}

// TestPlayerListenerCannotUnlockItems: the player listener neither serves the
// admin routes nor offers any other way out of Locked. Unknown paths there
// fall back to the dashboard's index.html with a 200, so this checks what was
// answered and what changed rather than a status code.
func TestPlayerListenerCannotUnlockItems(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	seedLockedItem(t, queries, "item-1", player.ID)
	if _, err := sqlDB.Exec(`INSERT INTO checkout_sessions (id, player_id, game_id, item_ids_json, status)
		VALUES ('session-1', ?, 'minecraft', '["item-1"]', 'Abandoned')`, player.ID); err != nil {
		t.Fatalf("seeding abandoned session: %v", err)
	}

	for _, prefix := range []string{"", "/api"} {
		path := prefix + "/admin/locked-items"
		if body := getPath(router, cookie, path).Body.String(); strings.Contains(body, "item-1") {
			t.Errorf("GET %s on the player listener listed locked items: %s", path, body)
		}
		for _, action := range []string{"return", "discard"} {
			postSessionJSON(t, router, cookie, path+"/item-1/resolve", map[string]any{"action": action})
			if state := getItem(t, queries, "item-1").VaultState; state != "Locked" {
				t.Fatalf("POST %s/item-1/resolve on the player listener moved the item to %s", path, state)
			}
		}
	}
	for path, body := range map[string]any{
		"/api/sessions":                     map[string]any{"gameId": "minecraft", "itemIds": []string{"item-1"}},
		"/api/sessions/session-1/claim":     map[string]any{"claimId": "client-a"},
		"/api/sessions/session-1/heartbeat": map[string]any{"items": []any{}},
		"/api/sessions/session-1/reconcile": map[string]any{"items": []any{}},
		"/api/shop/minecraft/sell":          map[string]any{"subcategory": "Coal", "quantity": 1},
	} {
		if rec := postSessionJSON(t, router, cookie, path, body); rec.Code < 400 {
			t.Errorf("POST %s: expected a refusal, got %d", path, rec.Code)
		}
		if item := getItem(t, queries, "item-1"); item.VaultState != "Locked" || item.Quantity != 10 {
			t.Fatalf("POST %s changed the locked item: state=%s qty=%d", path, item.VaultState, item.Quantity)
		}
	}
}
