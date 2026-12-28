package api

import (
	"net/http"
	"net/http/httptest"
	"testing"

	"golang.org/x/oauth2"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

func TestSameOriginWrites(t *testing.T) {
	handlers := &auth.Handlers{OAuthConfig: &oauth2.Config{RedirectURL: "https://vault.example.com/auth/discord/callback"}}
	guarded := sameOriginWrites(handlers)(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))

	for _, tc := range []struct {
		name    string
		method  string
		host    string
		headers map[string]string
		want    int
	}{
		{"no browser headers", http.MethodPost, "vault.example.com", nil, http.StatusOK},
		{"same origin", http.MethodPost, "vault.example.com", map[string]string{"Sec-Fetch-Site": "same-origin"}, http.StatusOK},
		{"sibling subdomain", http.MethodPost, "vault.example.com",
			map[string]string{"Sec-Fetch-Site": "same-site", "Origin": "https://other.example.com"}, http.StatusForbidden},
		{"another site", http.MethodPut, "vault.example.com",
			map[string]string{"Sec-Fetch-Site": "cross-site", "Origin": "https://example.org"}, http.StatusForbidden},
		{"older browser, another origin", http.MethodPost, "vault.example.com",
			map[string]string{"Origin": "https://other.example.com"}, http.StatusForbidden},
		{"older browser, host rewritten by a proxy", http.MethodPost, "vault:8080",
			map[string]string{"Origin": "https://vault.example.com"}, http.StatusOK},
		{"cross-site read", http.MethodGet, "vault.example.com", map[string]string{"Sec-Fetch-Site": "cross-site"}, http.StatusOK},
	} {
		t.Run(tc.name, func(t *testing.T) {
			req := httptest.NewRequest(tc.method, "/", nil)
			req.Host = tc.host
			for name, value := range tc.headers {
				req.Header.Set(name, value)
			}
			rec := httptest.NewRecorder()
			guarded.ServeHTTP(rec, req)
			if rec.Code != tc.want {
				t.Errorf("expected %d, got %d", tc.want, rec.Code)
			}
		})
	}
}

func TestOwnOriginIsEmptyWithoutARedirectURL(t *testing.T) {
	for name, handlers := range map[string]*auth.Handlers{
		"nil":       nil,
		"no config": {},
		"no URL":    {OAuthConfig: &oauth2.Config{}},
	} {
		if got := ownOrigin(handlers); got != "" {
			t.Errorf("%s: got %q, want empty", name, got)
		}
	}
}

// Both listeners must apply the check, ahead of any route.
func TestRoutersRefuseCrossOriginWrites(t *testing.T) {
	send := func(router http.Handler, cookie *http.Cookie, method, path string) int {
		req := httptest.NewRequest(method, path, nil)
		req.AddCookie(cookie)
		req.Header.Set("Sec-Fetch-Site", "same-site")
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, req)
		return rec.Code
	}

	router, sessions, queries, _ := newTestRouter(t)
	if _, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"}); err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, "player-1")
	if code := send(router, cookie, http.MethodPost, "/api/sessions"); code != http.StatusForbidden {
		t.Errorf("player router: expected 403, got %d", code)
	}
	if code := send(router, cookie, http.MethodGet, "/api/players/me"); code != http.StatusOK {
		t.Errorf("player router read: expected 200, got %d", code)
	}

	adminRouter, adminSessions, adminQueries := newTestAdminRouter(t, map[string]struct{}{"d-1": {}})
	if _, err := adminQueries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"}); err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	adminCookie := seedSession(t, adminSessions, "player-1")
	if code := send(adminRouter, adminCookie, http.MethodPut, "/admin/economy-config"); code != http.StatusForbidden {
		t.Errorf("admin router: expected 403, got %d", code)
	}
}
