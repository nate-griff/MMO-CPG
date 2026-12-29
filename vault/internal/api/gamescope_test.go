package api

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
)

func TestATokenWorksForItsOwnGameOnly(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	token, _ := seedToken(t, queries, "player-1") // minecraft
	cookie := seedSession(t, sessions, "player-1")

	for _, c := range []struct{ method, path, body string }{
		{"POST", "/api/players/me/items/import", `{"gameId":"stardew","items":[]}`},
		{"POST", "/api/players/me/items/import/preview", `{"gameId":"stardew","items":[]}`},
		{"POST", "/api/players/me/items/import/hold", `{"gameId":"stardew","items":[]}`},
		{"POST", "/api/games/stardew/eligibility", ""},
		{"POST", "/api/sessions", `{"gameId":"stardew","itemIds":["x"]}`},
		{"GET", "/api/players/me/sessions/active?gameId=stardew", ""},
		{"GET", "/api/players/me/sessions/active", ""},
		{"POST", "/api/shop/stardew/buy", `{"subcategory":"Coal","quantity":1}`},
		{"POST", "/api/shop/stardew/sell", `{"subcategory":"Coal","quantity":1}`},
		{"POST", "/api/shop/stardew/sell-direct", `{"nativeItemId":"x","quantity":1}`},
	} {
		if rec := do(router, c.method, c.path, c.body, token, nil); rec.Code != http.StatusForbidden {
			t.Errorf("%s %s with a minecraft token: expected 403, got %d", c.method, c.path, rec.Code)
		}
		// The dashboard is not tied to a game. What it gets here depends on the
		// route, but never the refusal above.
		if rec := do(router, c.method, c.path, c.body, "", cookie); rec.Code == http.StatusForbidden {
			t.Errorf("%s %s from the dashboard: got 403", c.method, c.path)
		}
	}

	for _, path := range []string{"/api/players/me", "/api/players/me/items"} {
		if rec := do(router, "GET", path, "", token, nil); rec.Code != http.StatusOK {
			t.Errorf("whole-vault read %s: expected 200, got %d", path, rec.Code)
		}
	}
	if rec := do(router, "POST", "/api/games/minecraft/eligibility", "", token, nil); rec.Code != http.StatusOK {
		t.Errorf("the token's own game: expected 200, got %d", rec.Code)
	}
}

func TestSessionOfAnotherGameIsRefused(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	token, _ := seedToken(t, queries, "player-1") // minecraft
	cookie := seedSession(t, sessions, "player-1")
	for id, gameID := range map[string]string{"theirs": "stardew", "ours": "minecraft"} {
		if _, err := sqlDB.Exec(`INSERT INTO checkout_sessions (id, player_id, game_id) VALUES (?, 'player-1', ?)`, id, gameID); err != nil {
			t.Fatalf("seeding session: %v", err)
		}
	}
	calls := []struct{ method, path, body string }{
		{"GET", "", ""},
		{"POST", "/claim", `{"claimId":"client-1"}`},
		{"POST", "/heartbeat", `{"items":[],"claimId":"client-1"}`},
		{"POST", "/reconcile", `{"items":[],"claimId":"client-1"}`},
	}
	refused := func(when string) {
		t.Helper()
		for _, c := range calls {
			if rec := do(router, c.method, "/api/sessions/theirs"+c.path, c.body, token, nil); rec.Code != http.StatusForbidden {
				t.Errorf("%s%s, %s: expected 403, got %d: %s", c.method, c.path, when, rec.Code, rec.Body.String())
			}
		}
	}

	refused("unclaimed")
	session, err := queries.GetCheckoutSessionByID(t.Context(), "theirs")
	if err != nil {
		t.Fatalf("GetCheckoutSessionByID: %v", err)
	}
	if session.Status != "Active" || session.ClaimID.Valid || session.LastHeartbeatAt.Valid {
		t.Errorf("a refused call changed the session: %+v", session)
	}

	if rec := do(router, "POST", "/api/sessions/theirs/claim", `{"claimId":"client-2"}`, "", cookie); rec.Code != http.StatusOK {
		t.Fatalf("claim with no game limit: expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	refused("claimed by another client")

	for _, c := range calls {
		if rec := do(router, c.method, "/api/sessions/ours"+c.path, c.body, token, nil); rec.Code != http.StatusOK {
			t.Errorf("%s%s on the token's own game: expected 200, got %d: %s", c.method, c.path, rec.Code, rec.Body.String())
		}
	}
}

// linkGame links a new client, sending body to link/start, and returns its token.
func linkGame(t *testing.T, router http.Handler, cookie *http.Cookie, body string) string {
	t.Helper()
	rec := do(router, "POST", "/api/adapter/link/start", body, "", nil)
	if rec.Code != http.StatusOK {
		t.Fatalf("link/start %s: %d %s", body, rec.Code, rec.Body.String())
	}
	var started struct {
		Code string `json:"code"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &started); err != nil {
		t.Fatalf("decoding link/start: %v", err)
	}
	code := `{"code":"` + started.Code + `"}`
	if rec := do(router, "POST", "/api/players/me/link-device", code, "", cookie); rec.Code != http.StatusOK {
		t.Fatalf("confirm: %d %s", rec.Code, rec.Body.String())
	}
	rec = do(router, "POST", "/api/adapter/link/poll", code, "", nil)
	var linked struct {
		Token string `json:"token"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &linked); err != nil || linked.Token == "" {
		t.Fatalf("poll: %d %s", rec.Code, rec.Body.String())
	}
	return linked.Token
}

func TestLinkStartStoresTheGame(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	cookie := seedSession(t, sessions, "player-1")

	for _, tc := range []struct{ body, game, other string }{
		{`{"gameId":"stardew"}`, "stardew", "minecraft"},
		{"", "minecraft", "stardew"},
		{"{}", "minecraft", "stardew"},
	} {
		token := linkGame(t, router, cookie, tc.body)
		if rec := do(router, "POST", "/api/games/"+tc.game+"/eligibility", "", token, nil); rec.Code != http.StatusOK {
			t.Errorf("link/start %q on %s: expected 200, got %d", tc.body, tc.game, rec.Code)
		}
		if rec := do(router, "POST", "/api/games/"+tc.other+"/eligibility", "", token, nil); rec.Code != http.StatusForbidden {
			t.Errorf("link/start %q on %s: expected 403, got %d", tc.body, tc.other, rec.Code)
		}
	}
}

func TestLinkStartRefusesABadBody(t *testing.T) {
	router, _, _, _ := newTestRouter(t)
	for _, body := range []string{`{"gameId":`, `{"gameId":7}`, `{"gameId":"` + strings.Repeat("g", maxGameIDLength+1) + `"}`} {
		if rec := do(router, "POST", "/api/adapter/link/start", body, "", nil); rec.Code != http.StatusBadRequest {
			t.Errorf("%.30s: expected 400, got %d", body, rec.Code)
		}
	}
}

func TestAllowGame(t *testing.T) {
	for _, tc := range []struct {
		name   string
		caller auth.Caller
		gameID string
		want   bool
	}{
		{"dashboard", auth.Caller{Kind: auth.CallerDashboard}, "stardew", true},
		{"client, own game", auth.Caller{Kind: auth.CallerClient, GameID: "minecraft"}, "minecraft", true},
		{"client, other game", auth.Caller{Kind: auth.CallerClient, GameID: "minecraft"}, "stardew", false},
		{"client, no game", auth.Caller{Kind: auth.CallerClient}, "", false},
		{"server, own game", auth.Caller{Kind: auth.CallerServer, GameID: "minecraft"}, "minecraft", true},
		{"server, other game", auth.Caller{Kind: auth.CallerServer, GameID: "minecraft"}, "stardew", false},
		{"server, no game", auth.Caller{Kind: auth.CallerServer}, "", false},
		{"unknown caller", auth.Caller{}, "minecraft", false},
	} {
		rec := httptest.NewRecorder()
		if got := allowGame(rec, tc.caller, tc.gameID); got != tc.want {
			t.Errorf("%s: got %v, want %v", tc.name, got, tc.want)
		}
		if !tc.want && rec.Code != http.StatusForbidden {
			t.Errorf("%s: expected 403, got %d", tc.name, rec.Code)
		}
	}
}
