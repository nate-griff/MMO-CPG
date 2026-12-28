package api

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

func seedToken(t *testing.T, queries *db.Queries, playerID string) (string, string) {
	t.Helper()
	raw, hash, err := auth.GenerateAdapterToken()
	if err != nil {
		t.Fatalf("GenerateAdapterToken: %v", err)
	}
	if _, err := queries.CreateAdapterToken(t.Context(), db.CreateAdapterTokenParams{
		TokenHash: hash, PlayerID: playerID, Label: "test", GameID: "minecraft",
	}); err != nil {
		t.Fatalf("CreateAdapterToken: %v", err)
	}
	return raw, hash
}

func seedPlayer(t *testing.T, queries *db.Queries, id string) {
	t.Helper()
	if _, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: id, DiscordID: "d-" + id, Username: id}); err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
}

func do(router http.Handler, method, path, body, token string, cookie *http.Cookie) *httptest.ResponseRecorder {
	req := httptest.NewRequest(method, path, bytes.NewBufferString(body))
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	if cookie != nil {
		req.AddCookie(cookie)
	}
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	return rec
}

func ageToken(t *testing.T, sqlDB *sql.DB, hash, created string, lastUsed any) {
	t.Helper()
	if _, err := sqlDB.Exec(
		`UPDATE adapter_tokens SET created_at = datetime('now', ?), last_used_at = datetime('now', ?) WHERE token_hash = ?`,
		created, lastUsed, hash,
	); err != nil {
		t.Fatalf("ageing token: %v", err)
	}
}

func TestAccountRoutesNeedADashboardSignIn(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	token, _ := seedToken(t, queries, "player-1")
	cookie := seedSession(t, sessions, "player-1")

	for _, path := range []string{
		"/api/players/me/link-device",
		"/api/players/me/vault-capacity/purchase",
		"/api/players/me/adapter-tokens/revoke",
	} {
		if rec := do(router, http.MethodPost, path, `{"code":"x"}`, token, nil); rec.Code != http.StatusUnauthorized {
			t.Errorf("%s with a mod token: expected 401, got %d: %s", path, rec.Code, rec.Body.String())
		}
		if rec := do(router, http.MethodPost, path, `{"code":"x"}`, "", cookie); rec.Code == http.StatusUnauthorized {
			t.Errorf("%s with a dashboard sign-in: got 401", path)
		}
	}
}

func TestRevokeUnlinksEveryGameOfThatPlayerOnly(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	seedPlayer(t, queries, "player-2")
	first, _ := seedToken(t, queries, "player-1")
	second, _ := seedToken(t, queries, "player-1")
	other, _ := seedToken(t, queries, "player-2")
	cookie := seedSession(t, sessions, "player-1")

	// A code confirmed but not yet collected must not outlive the revoke.
	start := do(router, http.MethodPost, "/api/adapter/link/start", "", "", nil)
	var started struct {
		Code string `json:"code"`
	}
	if err := json.Unmarshal(start.Body.Bytes(), &started); err != nil {
		t.Fatalf("unmarshalling: %v", err)
	}
	codeBody := `{"code":"` + started.Code + `"}`
	if rec := do(router, http.MethodPost, "/api/players/me/link-device", codeBody, "", cookie); rec.Code != http.StatusOK {
		t.Fatalf("confirm: %d %s", rec.Code, rec.Body.String())
	}

	rec := do(router, http.MethodPost, "/api/players/me/adapter-tokens/revoke", "", "", cookie)
	if rec.Code != http.StatusOK {
		t.Fatalf("revoke: %d %s", rec.Code, rec.Body.String())
	}
	var got struct {
		Revoked int64 `json:"revoked"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil || got.Revoked != 2 {
		t.Fatalf("expected 2 revoked, got %s", rec.Body.String())
	}

	for name, token := range map[string]string{"first": first, "second": second} {
		if rec := do(router, http.MethodGet, "/api/players/me", "", token, nil); rec.Code != http.StatusUnauthorized {
			t.Errorf("%s token after revoke: expected 401, got %d", name, rec.Code)
		}
	}
	if rec := do(router, http.MethodGet, "/api/players/me", "", other, nil); rec.Code != http.StatusOK {
		t.Errorf("another player's token: expected 200, got %d", rec.Code)
	}
	if rec := do(router, http.MethodPost, "/api/adapter/link/poll", codeBody, "", nil); rec.Code != http.StatusGone {
		t.Errorf("poll after revoke: expected 410, got %d: %s", rec.Code, rec.Body.String())
	}
}

func TestAModTokenStopsWorkingAfterNinetyIdleDays(t *testing.T) {
	router, _, queries, sqlDB := newTestRouter(t)
	seedPlayer(t, queries, "player-1")

	for _, tc := range []struct {
		name     string
		created  string
		lastUsed any
		want     int
	}{
		{"idle since last use", "-200 days", "-91 days", http.StatusUnauthorized},
		{"old but in use", "-200 days", "-89 days", http.StatusOK},
		{"never used, old", "-91 days", nil, http.StatusUnauthorized},
		{"never used, new", "-1 days", nil, http.StatusOK},
	} {
		token, hash := seedToken(t, queries, "player-1")
		ageToken(t, sqlDB, hash, tc.created, tc.lastUsed)
		if rec := do(router, http.MethodGet, "/api/players/me", "", token, nil); rec.Code != tc.want {
			t.Errorf("%s: expected %d, got %d", tc.name, tc.want, rec.Code)
		}
	}
}

func TestADatabaseFailureIsNotReportedAsABadToken(t *testing.T) {
	router, _, queries, sqlDB := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	token, _ := seedToken(t, queries, "player-1")
	sqlDB.Close()

	// The mod drops its link on 401, so a fault on the server must not look like one.
	if rec := do(router, http.MethodGet, "/api/players/me", "", token, nil); rec.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500, got %d: %s", rec.Code, rec.Body.String())
	}
}
