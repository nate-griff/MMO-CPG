package auth

import (
	"database/sql"
	"encoding/json"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"testing"

	"github.com/alexedwards/scs/v2"
	"golang.org/x/oauth2"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

func newTestQueries(t *testing.T) *db.Queries {
	t.Helper()
	path := filepath.Join(t.TempDir(), "test.db")
	sqlDB, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	t.Cleanup(func() { sqlDB.Close() })
	if err := migrations.Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}
	return db.New(sqlDB)
}

// fakeDiscord serves both the OAuth token endpoint and the user-info endpoint.
func fakeDiscord(t *testing.T) *httptest.Server {
	t.Helper()
	mux := http.NewServeMux()
	mux.HandleFunc("/oauth2/token", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		json.NewEncoder(w).Encode(map[string]any{
			"access_token": "fake-access-token",
			"token_type":   "Bearer",
			"expires_in":   604800,
		})
	})
	mux.HandleFunc("/users/@me", func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer fake-access-token" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		json.NewEncoder(w).Encode(map[string]any{
			"id":       "discord-user-1",
			"username": "testuser",
			"avatar":   "avatarhash",
		})
	})
	return httptest.NewServer(mux)
}

func TestLoginRedirectsToDiscordWithState(t *testing.T) {
	h := NewHandlers(&oauth2.Config{
		ClientID:    "client-id",
		RedirectURL: "http://localhost:8080/auth/discord/callback",
		Endpoint:    discordEndpoint,
	}, scs.New(), nil)

	req := httptest.NewRequest(http.MethodGet, "/auth/discord/login", nil)
	rec := httptest.NewRecorder()

	h.Sessions.LoadAndSave(http.HandlerFunc(h.Login)).ServeHTTP(rec, req)

	if rec.Code != http.StatusFound {
		t.Fatalf("expected 302, got %d", rec.Code)
	}
	loc, err := url.Parse(rec.Header().Get("Location"))
	if err != nil {
		t.Fatalf("parsing Location header: %v", err)
	}
	if loc.Query().Get("client_id") != "client-id" {
		t.Fatalf("expected client_id=client-id in redirect, got %q", loc.Query().Get("client_id"))
	}
	if loc.Query().Get("state") == "" {
		t.Fatal("expected non-empty state param in redirect")
	}
}

func TestFullOAuthRoundTripCreatesPlayerAndSession(t *testing.T) {
	discord := fakeDiscord(t)
	defer discord.Close()

	queries := newTestQueries(t)
	sessions := scs.New()

	oauthCfg := &oauth2.Config{
		ClientID:     "client-id",
		ClientSecret: "client-secret",
		RedirectURL:  "http://localhost:8080/auth/discord/callback",
		Endpoint: oauth2.Endpoint{
			AuthURL:  discord.URL + "/oauth2/authorize",
			TokenURL: discord.URL + "/oauth2/token",
		},
	}
	h := NewHandlers(oauthCfg, sessions, queries)
	h.UserInfoURL = discord.URL + "/users/@me"

	mux := http.NewServeMux()
	mux.HandleFunc("/auth/discord/login", h.Login)
	mux.HandleFunc("/auth/discord/callback", h.Callback)

	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	defer srv.Close()

	jar, _ := cookiejar.New(nil)
	client := &http.Client{
		Jar: jar,
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}

	resp, err := client.Get(srv.URL + "/auth/discord/login")
	if err != nil {
		t.Fatalf("GET login: %v", err)
	}
	resp.Body.Close()
	loc, err := url.Parse(resp.Header.Get("Location"))
	if err != nil {
		t.Fatalf("parsing login redirect: %v", err)
	}
	state := loc.Query().Get("state")
	if state == "" {
		t.Fatal("expected state in login redirect")
	}

	callbackURL := srv.URL + "/auth/discord/callback?code=fake-code&state=" + state
	resp, err = client.Get(callbackURL)
	if err != nil {
		t.Fatalf("GET callback: %v", err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusFound {
		t.Fatalf("expected 302 from callback, got %d", resp.StatusCode)
	}

	player, err := queries.GetPlayerByDiscordID(t.Context(), "discord-user-1")
	if err != nil {
		t.Fatalf("expected player to be created: %v", err)
	}
	if player.Username != "testuser" {
		t.Fatalf("expected username 'testuser', got %q", player.Username)
	}

	var gotPlayerID string
	mux.HandleFunc("/whoami", func(w http.ResponseWriter, r *http.Request) {
		gotPlayerID = sessions.GetString(r.Context(), SessionKeyPlayerID)
	})
	resp, err = client.Get(srv.URL + "/whoami")
	if err != nil {
		t.Fatalf("GET whoami: %v", err)
	}
	resp.Body.Close()
	if gotPlayerID != player.ID {
		t.Fatalf("expected session playerID %q, got %q", player.ID, gotPlayerID)
	}
}

func TestCallbackRejectsMismatchedState(t *testing.T) {
	queries := newTestQueries(t)
	sessions := scs.New()
	h := NewHandlers(&oauth2.Config{Endpoint: discordEndpoint}, sessions, queries)

	mux := http.NewServeMux()
	mux.HandleFunc("/auth/discord/login", h.Login)
	mux.HandleFunc("/auth/discord/callback", h.Callback)
	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	defer srv.Close()

	jar, _ := cookiejar.New(nil)
	client := &http.Client{Jar: jar, CheckRedirect: func(req *http.Request, via []*http.Request) error {
		return http.ErrUseLastResponse
	}}

	resp, err := client.Get(srv.URL + "/auth/discord/login")
	if err != nil {
		t.Fatalf("GET login: %v", err)
	}
	resp.Body.Close()

	resp, err = client.Get(srv.URL + "/auth/discord/callback?code=fake-code&state=wrong-state")
	if err != nil {
		t.Fatalf("GET callback: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 for mismatched state, got %d", resp.StatusCode)
	}
}
