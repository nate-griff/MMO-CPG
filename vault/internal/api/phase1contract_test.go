package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// TestPhase1FullContract walks the entire mod-facing flow the spec
// describes — link, import, checkout, claim, heartbeat, reconcile, shop —
// against a real router with no Minecraft client involved. This is the
// automated coverage the spec's Local Dev & Testing section calls for in
// place of the mod's own (unautomatable-here) manual test passes.
func TestPhase1FullContract(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	if _, err := queries.CreateWallet(t.Context(), player.ID); err != nil {
		t.Fatalf("CreateWallet: %v", err)
	}
	if _, err := queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25}); err != nil {
		t.Fatalf("CreateVaultCapacity: %v", err)
	}
	dashboardCookie := seedSession(t, sessions, player.ID)

	// 1. Link: mod starts a code, dashboard confirms it, mod polls for a token.
	startRec := httptest.NewRecorder()
	router.ServeHTTP(startRec, httptest.NewRequest(http.MethodPost, "/api/adapter/link/start", nil))
	var link struct{ Code string `json:"code"` }
	json.Unmarshal(startRec.Body.Bytes(), &link)

	confirmBody, _ := json.Marshal(map[string]string{"code": link.Code})
	confirmReq := httptest.NewRequest(http.MethodPost, "/api/players/me/link-device", bytes.NewReader(confirmBody))
	confirmReq.AddCookie(dashboardCookie)
	router.ServeHTTP(httptest.NewRecorder(), confirmReq)

	// Poll is POST-with-body, not GET-with-query-param (issue #72 item 3c) --
	// see pollRequest in adapterlink_test.go, same package, for why.
	pollRec := httptest.NewRecorder()
	router.ServeHTTP(pollRec, pollRequest(link.Code))
	var claimed struct{ Token string `json:"token"` }
	json.Unmarshal(pollRec.Body.Bytes(), &claimed)
	if claimed.Token == "" {
		t.Fatalf("expected a token from poll, got %s", pollRec.Body.String())
	}
	authHeader := "Bearer " + claimed.Token

	doAuthed := func(method, path string, body []byte) *httptest.ResponseRecorder {
		var reader *bytes.Reader
		if body != nil {
			reader = bytes.NewReader(body)
		} else {
			reader = bytes.NewReader(nil)
		}
		req := httptest.NewRequest(method, path, reader)
		req.Header.Set("Authorization", authHeader)
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, req)
		return rec
	}

	// 2. Import a diamond sword using the mod's bearer token, not a cookie.
	importBody, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items": []map[string]any{
			{"nativeItemId": "minecraft:diamond_sword", "quantity": 1, "currentDurability": 1561, "maxDurability": 1561},
		},
	})
	importRec := doAuthed(http.MethodPost, "/api/players/me/items/import", importBody)
	if importRec.Code != http.StatusOK {
		t.Fatalf("import: expected 200, got %d: %s", importRec.Code, importRec.Body.String())
	}
	var imported struct {
		Imported []struct{ ID string `json:"id"` } `json:"imported"`
	}
	json.Unmarshal(importRec.Body.Bytes(), &imported)
	if len(imported.Imported) != 1 {
		t.Fatalf("expected 1 imported item, got %+v", imported)
	}
	itemID := imported.Imported[0].ID

	// 3. Checkout: create a session for the imported item.
	sessionBody, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": []string{itemID}})
	sessionRec := doAuthed(http.MethodPost, "/api/sessions", sessionBody)
	if sessionRec.Code != http.StatusOK {
		t.Fatalf("create session: expected 200, got %d: %s", sessionRec.Code, sessionRec.Body.String())
	}
	var session struct{ ID string `json:"id"` }
	json.Unmarshal(sessionRec.Body.Bytes(), &session)

	// 4. Claim: mod fetches the active session and resolves the native item.
	claimRec := doAuthed(http.MethodGet, "/api/sessions/"+session.ID, nil)
	if claimRec.Code != http.StatusOK {
		t.Fatalf("claim: expected 200, got %d: %s", claimRec.Code, claimRec.Body.String())
	}
	var claimedSession struct {
		Items []struct{ NativeItemID string `json:"nativeItemId"` } `json:"items"`
	}
	json.Unmarshal(claimRec.Body.Bytes(), &claimedSession)
	if len(claimedSession.Items) != 1 || claimedSession.Items[0].NativeItemID != "minecraft:diamond_sword" {
		t.Fatalf("expected claim to resolve minecraft:diamond_sword, got %+v", claimedSession.Items)
	}

	// 5. Heartbeat: report durability drop.
	heartbeatBody, _ := json.Marshal(map[string]any{
		"items": []map[string]any{{"itemId": itemID, "durability": 0.9}},
	})
	heartbeatRec := doAuthed(http.MethodPost, "/api/sessions/"+session.ID+"/heartbeat", heartbeatBody)
	if heartbeatRec.Code != http.StatusOK {
		t.Fatalf("heartbeat: expected 200, got %d: %s", heartbeatRec.Code, heartbeatRec.Body.String())
	}

	// 6. Reconcile: logout, return item to Stored.
	reconcileBody, _ := json.Marshal(map[string]any{
		"items": []map[string]any{{"itemId": itemID, "durability": 0.85, "quantity": 1}},
	})
	reconcileRec := doAuthed(http.MethodPost, "/api/sessions/"+session.ID+"/reconcile", reconcileBody)
	if reconcileRec.Code != http.StatusOK {
		t.Fatalf("reconcile: expected 200, got %d: %s", reconcileRec.Code, reconcileRec.Body.String())
	}
	item, err := queries.GetCanonicalItemByID(t.Context(), itemID)
	if err != nil {
		t.Fatalf("GetCanonicalItemByID: %v", err)
	}
	if item.VaultState != "Stored" {
		t.Errorf("expected item Stored after reconcile, got %q", item.VaultState)
	}

	// 7. Shop: import + sell a stack of coal for coins (the spec's actual
	// "done when" scenario), using the same adapter token throughout.
	coalImportBody, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items":  []map[string]any{{"nativeItemId": "minecraft:coal", "quantity": 20}},
	})
	doAuthed(http.MethodPost, "/api/players/me/items/import", coalImportBody)

	sellBody, _ := json.Marshal(map[string]any{"subcategory": "Coal", "quantity": 20})
	sellRec := doAuthed(http.MethodPost, "/api/shop/minecraft/sell", sellBody)
	if sellRec.Code != http.StatusOK {
		t.Fatalf("sell: expected 200, got %d: %s", sellRec.Code, sellRec.Body.String())
	}
	var sellResult struct{ Balance int64 `json:"balance"` }
	json.Unmarshal(sellRec.Body.Bytes(), &sellResult)
	if sellResult.Balance != 700 { // Coal sell_price 35 (migration 00006's tuned value) * 20
		t.Errorf("expected balance 700 after selling 20 coal, got %d", sellResult.Balance)
	}
}
