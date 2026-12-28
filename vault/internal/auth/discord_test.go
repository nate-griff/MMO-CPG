package auth

import (
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"testing"
	"time"

	"github.com/alexedwards/scs/v2"
	"golang.org/x/oauth2"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

func newTestQueries(t *testing.T) (*db.Queries, *sql.DB) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "test.db")
	// concurrencyDsnPragmas (discord_concurrency_test.go) duplicates
	// cmd/vault/main.go's dsnPragmas constant. This harness used to open
	// with no DSN pragmas at all, silently leaving foreign_keys at SQLite's
	// default of OFF -- the same drift Should-fix #3 (rc.2 stabilization)
	// fixed in internal/api/router_test.go and
	// internal/reconcile/abandon_test.go, folded in here too since it's the
	// identical green-CI/broken-live gap (issues #73, #88) regardless of
	// which package's test harness has it. See
	// TestNewTestQueriesEnforcesForeignKeys below.
	sqlDB, err := sql.Open("sqlite", path+concurrencyDsnPragmas)
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	t.Cleanup(func() { sqlDB.Close() })
	if err := migrations.Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}
	return db.New(sqlDB), sqlDB
}

// TestNewTestQueriesEnforcesForeignKeys proves newTestQueries now genuinely
// enforces foreign keys, the same way
// api.TestNewTestRouterEnforcesForeignKeys and
// reconcile.TestNewTestQueriesEnforcesForeignKeys do for their own harnesses.
func TestNewTestQueriesEnforcesForeignKeys(t *testing.T) {
	queries, _ := newTestQueries(t)
	_, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	if _, err := queries.CreateAdapterToken(t.Context(), db.CreateAdapterTokenParams{
		TokenHash: "hash", PlayerID: "no-such-player", Label: "test", GameID: "minecraft",
	}); err == nil {
		t.Fatal("expected inserting an adapter_tokens row with a nonexistent player_id to fail under foreign_keys=on, but it succeeded")
	}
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

// fakeDiscordWithUsername serves both the OAuth token endpoint and the
// user-info endpoint, like fakeDiscord, but reads the returned username from
// username on every request to /users/@me — letting a test simulate the
// same Discord user renaming between logins.
func fakeDiscordWithUsername(t *testing.T, username *string) *httptest.Server {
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
			"username": *username,
			"avatar":   "avatarhash",
		})
	})
	return httptest.NewServer(mux)
}

// sessionCookieValue returns the "session" cookie's current value from jar
// for u, or "" if it isn't set.
func sessionCookieValue(t *testing.T, jar http.CookieJar, u *url.URL) string {
	t.Helper()
	for _, c := range jar.Cookies(u) {
		if c.Name == "session" {
			return c.Value
		}
	}
	return ""
}

func TestLoginRedirectsToDiscordWithState(t *testing.T) {
	h := NewHandlers(&oauth2.Config{
		ClientID:    "client-id",
		RedirectURL: "http://localhost:8080/auth/discord/callback",
		Endpoint:    discordEndpoint,
	}, scs.New(), nil, nil)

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

	queries, sqlDB := newTestQueries(t)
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
	h := NewHandlers(oauthCfg, sessions, queries, sqlDB)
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

	// Capture the session cookie's value before the callback so we can prove
	// below that Callback's h.Sessions.RenewToken(ctx) call actually issued a
	// new session token (regression guard for the session-fixation fix), not
	// just that the OAuth flow completed successfully.
	srvURL, err := url.Parse(srv.URL)
	if err != nil {
		t.Fatalf("parsing server URL: %v", err)
	}
	beforeSession := sessionCookieValue(t, jar, srvURL)
	if beforeSession == "" {
		t.Fatal("expected a session cookie to exist after the login redirect")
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

	afterSession := sessionCookieValue(t, jar, srvURL)
	if afterSession == "" {
		t.Fatal("expected a session cookie to exist after the callback")
	}
	if afterSession == beforeSession {
		t.Fatal("expected the session token to be renewed by the callback (cookie value should change), but it did not")
	}

	player, err := queries.GetPlayerByDiscordID(t.Context(), "discord-user-1")
	if err != nil {
		t.Fatalf("expected player to be created: %v", err)
	}
	if player.Username != "testuser" {
		t.Fatalf("expected username 'testuser', got %q", player.Username)
	}
	wantAvatarURL := "https://cdn.discordapp.com/avatars/discord-user-1/avatarhash.png"
	if player.AvatarUrl.String != wantAvatarURL {
		t.Fatalf("expected avatar URL %q, got %q", wantAvatarURL, player.AvatarUrl.String)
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

// TestCallbackRefreshesUsernameOnSubsequentLogin is the regression test for
// the "keep players.username fresh on every login" fix: RequireAdmin keys
// off the immutable Discord user ID, not username, but a stale username
// displayed in the UI (or matched against old allowlist entries by anyone
// still reading it that way) is a related staleness bug worth closing while
// touching this code. Logs the same Discord user in twice with a different
// username the second time, and asserts the stored player.Username reflects
// the second login, not the first.
func TestCallbackRefreshesUsernameOnSubsequentLogin(t *testing.T) {
	username := "firstname"
	discord := fakeDiscordWithUsername(t, &username)
	defer discord.Close()

	queries, sqlDB := newTestQueries(t)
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
	h := NewHandlers(oauthCfg, sessions, queries, sqlDB)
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

	login := func() {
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

		resp, err = client.Get(srv.URL + "/auth/discord/callback?code=fake-code&state=" + state)
		if err != nil {
			t.Fatalf("GET callback: %v", err)
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusFound {
			t.Fatalf("expected 302 from callback, got %d", resp.StatusCode)
		}
	}

	login() // first login creates the player with username "firstname"

	player, err := queries.GetPlayerByDiscordID(t.Context(), "discord-user-1")
	if err != nil {
		t.Fatalf("expected player to be created after first login: %v", err)
	}
	if player.Username != "firstname" {
		t.Fatalf("expected username %q after first login, got %q", "firstname", player.Username)
	}
	firstPlayerID := player.ID

	username = "secondname" // the same Discord user renames before logging in again
	login()

	player, err = queries.GetPlayerByDiscordID(t.Context(), "discord-user-1")
	if err != nil {
		t.Fatalf("GetPlayerByDiscordID after second login: %v", err)
	}
	if player.ID != firstPlayerID {
		t.Fatalf("expected the same player row to be reused across logins, got a different ID %q vs %q", player.ID, firstPlayerID)
	}
	if player.Username != "secondname" {
		t.Fatalf("expected username to be refreshed to %q after second login, got %q", "secondname", player.Username)
	}
}

func TestCallbackBootstrapsWalletAndVaultCapacity(t *testing.T) {
	discord := fakeDiscord(t)
	defer discord.Close()

	queries, sqlDB := newTestQueries(t)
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
	h := NewHandlers(oauthCfg, sessions, queries, sqlDB)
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

	resp, err = client.Get(srv.URL + "/auth/discord/callback?code=fake-code&state=" + state)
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

	wallet, err := queries.GetWalletByPlayerID(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("expected wallet to be created for new player: %v", err)
	}
	if wallet.Balance != 0 {
		t.Errorf("expected starting balance 0, got %d", wallet.Balance)
	}

	cap, err := queries.GetVaultCapacityByPlayerID(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("expected vault capacity to be created for new player: %v", err)
	}
	econCfg, err := queries.GetEconomyConfig(t.Context())
	if err != nil {
		t.Fatalf("GetEconomyConfig: %v", err)
	}
	if cap.Slots != econCfg.StartingSlots {
		t.Errorf("expected starting slots %d, got %d", econCfg.StartingSlots, cap.Slots)
	}
}

func TestCallbackRejectsMismatchedState(t *testing.T) {
	queries, sqlDB := newTestQueries(t)
	sessions := scs.New()
	h := NewHandlers(&oauth2.Config{Endpoint: discordEndpoint}, sessions, queries, sqlDB)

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

func TestRequireSessionUnauthorized(t *testing.T) {
	sessions := scs.New()
	middleware := RequireSession(sessions)

	mux := http.NewServeMux()
	nextHandlerCalled := false
	mux.Handle("/protected", middleware(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		nextHandlerCalled = true
		w.WriteHeader(http.StatusOK)
	})))

	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	defer srv.Close()

	jar, _ := cookiejar.New(nil)
	client := &http.Client{Jar: jar}

	// Request without player ID in session should return 401
	resp, err := client.Get(srv.URL + "/protected")
	if err != nil {
		t.Fatalf("GET protected: %v", err)
	}
	resp.Body.Close()

	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401, got %d", resp.StatusCode)
	}
	if nextHandlerCalled {
		t.Fatal("next handler should not be called when no player ID")
	}
}

func TestRequireSessionAuthorized(t *testing.T) {
	sessions := scs.New()
	middleware := RequireSession(sessions)

	mux := http.NewServeMux()

	// Setup handler to put player ID in session
	mux.HandleFunc("/setup", func(w http.ResponseWriter, r *http.Request) {
		sessions.Put(r.Context(), SessionKeyPlayerID, "test-player-id")
		w.WriteHeader(http.StatusOK)
	})

	// Protected handler
	nextHandlerCalled := false
	mux.Handle("/protected", middleware(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		nextHandlerCalled = true
		w.WriteHeader(http.StatusOK)
	})))

	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	defer srv.Close()

	jar, _ := cookiejar.New(nil)
	client := &http.Client{Jar: jar}

	// First set player ID in session
	resp, err := client.Get(srv.URL + "/setup")
	if err != nil {
		t.Fatalf("GET setup: %v", err)
	}
	resp.Body.Close()

	// Request with player ID in session should succeed
	resp, err = client.Get(srv.URL + "/protected")
	if err != nil {
		t.Fatalf("GET protected: %v", err)
	}
	resp.Body.Close()

	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200, got %d", resp.StatusCode)
	}
	if !nextHandlerCalled {
		t.Fatal("next handler should be called when player ID exists")
	}
}

func TestLogout(t *testing.T) {
	queries, sqlDB := newTestQueries(t)
	sessions := scs.New()
	h := NewHandlers(&oauth2.Config{Endpoint: discordEndpoint}, sessions, queries, sqlDB)

	mux := http.NewServeMux()

	// Setup handler to put player ID in session
	mux.HandleFunc("/setup", func(w http.ResponseWriter, r *http.Request) {
		sessions.Put(r.Context(), SessionKeyPlayerID, "test-player-id")
		w.WriteHeader(http.StatusOK)
	})

	mux.HandleFunc("/logout", h.Logout)

	// Check handler to verify player ID presence
	mux.HandleFunc("/check", func(w http.ResponseWriter, r *http.Request) {
		playerID := sessions.GetString(r.Context(), SessionKeyPlayerID)
		if playerID != "" {
			w.WriteHeader(http.StatusOK)
		} else {
			w.WriteHeader(http.StatusNoContent)
		}
	})

	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	defer srv.Close()

	jar, _ := cookiejar.New(nil)
	client := &http.Client{Jar: jar}

	// Set player ID in session
	resp, err := client.Get(srv.URL + "/setup")
	if err != nil {
		t.Fatalf("GET setup: %v", err)
	}
	resp.Body.Close()

	// Call logout
	resp, err = client.Get(srv.URL + "/logout")
	if err != nil {
		t.Fatalf("GET logout: %v", err)
	}
	resp.Body.Close()

	if resp.StatusCode != http.StatusNoContent {
		t.Fatalf("expected 204 from logout, got %d", resp.StatusCode)
	}

	// Verify player ID is no longer in session
	resp, err = client.Get(srv.URL + "/check")
	if err != nil {
		t.Fatalf("GET check: %v", err)
	}
	resp.Body.Close()

	if resp.StatusCode != http.StatusNoContent {
		t.Fatalf("expected 204 (no player ID in session), got %d", resp.StatusCode)
	}
}

// loginAgainst drives a login whose Discord side is served by discord, and
// returns the callback's status code.
func loginAgainst(t *testing.T, discord http.Handler) (status int, queries *db.Queries) {
	t.Helper()
	discordSrv := httptest.NewServer(discord)
	t.Cleanup(discordSrv.Close)

	queries, sqlDB := newTestQueries(t)
	sessions := scs.New()
	h := NewHandlers(&oauth2.Config{
		ClientID:     "client-id",
		ClientSecret: "client-secret",
		RedirectURL:  "http://localhost:8080/auth/discord/callback",
		Endpoint: oauth2.Endpoint{
			AuthURL:  discordSrv.URL + "/oauth2/authorize",
			TokenURL: discordSrv.URL + "/oauth2/token",
		},
	}, sessions, queries, sqlDB)
	h.UserInfoURL = discordSrv.URL + "/users/@me"

	mux := http.NewServeMux()
	mux.HandleFunc("/auth/discord/login", h.Login)
	mux.HandleFunc("/auth/discord/callback", h.Callback)
	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	t.Cleanup(srv.Close)

	jar, _ := cookiejar.New(nil)
	client := &http.Client{Jar: jar, CheckRedirect: func(req *http.Request, via []*http.Request) error {
		return http.ErrUseLastResponse
	}}
	resp, err := client.Get(srv.URL + "/auth/discord/login")
	if err != nil {
		t.Fatalf("GET login: %v", err)
	}
	resp.Body.Close()
	loc, err := url.Parse(resp.Header.Get("Location"))
	if err != nil {
		t.Fatalf("parsing login redirect: %v", err)
	}
	resp, err = client.Get(srv.URL + "/auth/discord/callback?code=fake-code&state=" + loc.Query().Get("state"))
	if err != nil {
		t.Fatalf("GET callback: %v", err)
	}
	resp.Body.Close()
	return resp.StatusCode, queries
}

func TestCallbackRejectsADiscordReplyWithoutAnID(t *testing.T) {
	discord := http.NewServeMux()
	discord.HandleFunc("/oauth2/token", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.Write([]byte(`{"access_token":"fake-access-token","token_type":"Bearer"}`))
	})
	discord.HandleFunc("/users/@me", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.Write([]byte(`{}`))
	})

	status, queries := loginAgainst(t, discord)
	if status != http.StatusBadGateway {
		t.Errorf("expected 502, got %d", status)
	}
	if _, err := queries.GetPlayerByDiscordID(t.Context(), ""); !errors.Is(err, sql.ErrNoRows) {
		t.Errorf("expected no player with an empty Discord ID, got err=%v", err)
	}
}

func TestCallbackGivesUpOnAHungTokenExchange(t *testing.T) {
	original := discordHTTPClient
	discordHTTPClient = &http.Client{Timeout: 100 * time.Millisecond}
	t.Cleanup(func() { discordHTTPClient = original })

	// Released before the test ends, because closing the test server waits
	// for its handlers to return.
	release := make(chan struct{})
	discord := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		select {
		case <-release:
		case <-time.After(5 * time.Second):
		}
	})

	start := time.Now()
	status, _ := loginAgainst(t, discord)
	elapsed := time.Since(start)
	close(release)
	if status != http.StatusBadGateway {
		t.Errorf("expected 502, got %d", status)
	}
	if elapsed > 4*time.Second {
		t.Errorf("callback took %v, expected it to give up quickly", elapsed)
	}
}
