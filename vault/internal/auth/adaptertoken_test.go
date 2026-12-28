package auth

import (
	"database/sql"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"

	"github.com/alexedwards/scs/sqlite3store"
	"github.com/alexedwards/scs/v2"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

// newAdapterTestQueries also returns the raw *sql.DB (not just *db.Queries)
// so tests that need to inspect the session store's backing table directly
// (sqlite3store.New(sqlDB), the same wiring cmd/vault/main.go uses) can wire
// a real SQLite-backed scs.SessionManager instead of the default in-memory
// store.
func newAdapterTestQueries(t *testing.T) (*db.Queries, *sql.DB) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "test.db")
	// concurrencyDsnPragmas (discord_concurrency_test.go) duplicates
	// cmd/vault/main.go's dsnPragmas constant. This harness used to open
	// with no DSN pragmas at all, silently leaving foreign_keys at SQLite's
	// default of OFF -- the same drift Should-fix #3 (rc.2 stabilization)
	// fixed in internal/api/router_test.go and
	// internal/reconcile/abandon_test.go, folded in here too since it's the
	// identical green-CI/broken-live gap (issues #73, #88) regardless of
	// which package's test harness has it: adapter_tokens.player_id, the
	// very table this file's tests exercise, is REFERENCES players(id). See
	// TestNewAdapterTestQueriesEnforcesForeignKeys below.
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

// TestNewAdapterTestQueriesEnforcesForeignKeys proves newAdapterTestQueries
// now genuinely enforces foreign keys, the same way
// api.TestNewTestRouterEnforcesForeignKeys and
// reconcile.TestNewTestQueriesEnforcesForeignKeys do for their own harnesses.
func TestNewAdapterTestQueriesEnforcesForeignKeys(t *testing.T) {
	queries, _ := newAdapterTestQueries(t)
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

func TestGenerateAdapterTokenHashIsDeterministic(t *testing.T) {
	raw, hash, err := GenerateAdapterToken()
	if err != nil {
		t.Fatalf("GenerateAdapterToken: %v", err)
	}
	if raw == "" || hash == "" || raw == hash {
		t.Fatalf("expected distinct non-empty raw/hash, got %q / %q", raw, hash)
	}
	if HashAdapterToken(raw) != hash {
		t.Fatal("HashAdapterToken(raw) must reproduce the same hash GenerateAdapterToken returned")
	}
}

func TestRequireAdapterTokenOrSessionRejectsMissingAuth(t *testing.T) {
	queries, _ := newAdapterTestQueries(t)
	sessions := scs.New()
	middleware := RequireAdapterTokenOrSession(sessions, queries)

	mux := http.NewServeMux()
	mux.Handle("/api/test", middleware(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
	})))
	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	defer srv.Close()

	resp, err := http.Get(srv.URL + "/api/test")
	if err != nil {
		t.Fatalf("GET: %v", err)
	}
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401, got %d", resp.StatusCode)
	}
}

func TestRequireAdapterTokenOrSessionAcceptsValidBearerToken(t *testing.T) {
	queries, _ := newAdapterTestQueries(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	raw, hash, err := GenerateAdapterToken()
	if err != nil {
		t.Fatalf("GenerateAdapterToken: %v", err)
	}
	if _, err := queries.CreateAdapterToken(t.Context(), db.CreateAdapterTokenParams{TokenHash: hash, PlayerID: player.ID, Label: "test", GameID: "minecraft"}); err != nil {
		t.Fatalf("CreateAdapterToken: %v", err)
	}

	sessions := scs.New()
	middleware := RequireAdapterTokenOrSession(sessions, queries)
	var seenPlayerID string
	mux := http.NewServeMux()
	mux.Handle("/api/test", middleware(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// Bearer auth no longer populates the scs session at all -- that's
		// the fix this whole file exists to verify -- so the downstream
		// handler must resolve the player id via PlayerID, the mechanism
		// every real handler in internal/api now uses, not a direct
		// sessions.GetString call.
		seenPlayerID = PlayerID(r, sessions)
		w.WriteHeader(http.StatusOK)
	})))
	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	defer srv.Close()

	req, _ := http.NewRequest(http.MethodGet, srv.URL+"/api/test", nil)
	req.Header.Set("Authorization", "Bearer "+raw)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("GET: %v", err)
	}
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200, got %d", resp.StatusCode)
	}
	if seenPlayerID != player.ID {
		t.Errorf("expected downstream handler to see player ID %q, got %q", player.ID, seenPlayerID)
	}
}

func TestRequireAdapterTokenOrSessionRejectsUnknownToken(t *testing.T) {
	queries, _ := newAdapterTestQueries(t)
	sessions := scs.New()
	middleware := RequireAdapterTokenOrSession(sessions, queries)
	mux := http.NewServeMux()
	mux.Handle("/api/test", middleware(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
	})))
	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	defer srv.Close()

	req, _ := http.NewRequest(http.MethodGet, srv.URL+"/api/test", nil)
	req.Header.Set("Authorization", "Bearer not-a-real-token")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("GET: %v", err)
	}
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401, got %d", resp.StatusCode)
	}
}

// seedCookieSession drives a LoadAndSave-wrapped handler to produce a real
// session cookie for playerID against sessions, without going through the
// full Discord OAuth round trip (already covered by discord_test.go). Mirrors
// internal/api/router_test.go's seedSession helper.
func seedCookieSession(t *testing.T, sessions *scs.SessionManager, playerID string) *http.Cookie {
	t.Helper()
	seed := sessions.LoadAndSave(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sessions.Put(r.Context(), SessionKeyPlayerID, playerID)
	}))
	rec := httptest.NewRecorder()
	seed.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/", nil))
	for _, c := range rec.Result().Cookies() {
		if c.Name == "session" {
			return c
		}
	}
	t.Fatal("expected a session cookie to be set")
	return nil
}

// TestRequireAdapterTokenOrSessionBearerAuthDoesNotTouchSessionStore is the
// regression test for the bug this fix addresses.
//
// Before this change, RequireAdapterTokenOrSession's bearer-token branch
// called sessions.RenewToken + sessions.Put on every valid bearer-token
// request. scs's LoadAndSave (wrapping the whole router) treats that as "this
// session was modified" and therefore (a) commits a brand-new row to the
// session store's backing table on every single request and (b) emits a
// Set-Cookie header on the response -- even though the Minecraft mod never
// sends or stores cookies, so both were pure waste, repeated on every one of
// the mod's API calls (Shop trades, Import, Claim, wallet polling). This is
// reasoned through rather than re-run against the pre-fix code: scs's
// modification-tracking triggers a Commit on any Put during the request,
// unconditionally, regardless of whether a cookie came in -- there is no
// existing-session check on the write path, only on the read path this
// middleware's cookie branch already uses (the early return above). Both
// assertions below -- zero Set-Cookie headers, zero new session rows -- would
// have failed before this fix: sessions.Put's write is what produces the new
// row, and LoadAndSave's post-handler save step is what turns a modified
// session into a Set-Cookie header on the response.
//
// This wires the SessionManager to a real SQLite-backed store
// (sqlite3store.New(sqlDB), matching cmd/vault/main.go's production wiring)
// instead of the default in-memory store the other tests in this file use,
// specifically so the "sessions" table (internal/migrations/sql/00001_initial_schema.sql)
// can be queried directly through the test's own DB handle.
func TestRequireAdapterTokenOrSessionBearerAuthDoesNotTouchSessionStore(t *testing.T) {
	queries, sqlDB := newAdapterTestQueries(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	raw, hash, err := GenerateAdapterToken()
	if err != nil {
		t.Fatalf("GenerateAdapterToken: %v", err)
	}
	if _, err := queries.CreateAdapterToken(t.Context(), db.CreateAdapterTokenParams{TokenHash: hash, PlayerID: player.ID, Label: "test", GameID: "minecraft"}); err != nil {
		t.Fatalf("CreateAdapterToken: %v", err)
	}

	sessions := scs.New()
	sessions.Store = sqlite3store.New(sqlDB)
	middleware := RequireAdapterTokenOrSession(sessions, queries)
	mux := http.NewServeMux()
	mux.Handle("/api/test", middleware(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
	})))
	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	defer srv.Close()

	countSessionRows := func() int {
		t.Helper()
		var n int
		if err := sqlDB.QueryRow("SELECT COUNT(*) FROM sessions").Scan(&n); err != nil {
			t.Fatalf("counting session rows: %v", err)
		}
		return n
	}

	if before := countSessionRows(); before != 0 {
		t.Fatalf("expected zero session rows before any request, got %d", before)
	}

	req, _ := http.NewRequest(http.MethodGet, srv.URL+"/api/test", nil)
	req.Header.Set("Authorization", "Bearer "+raw)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("GET: %v", err)
	}
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200, got %d", resp.StatusCode)
	}

	if setCookie := resp.Header.Values("Set-Cookie"); len(setCookie) != 0 {
		t.Errorf("expected no Set-Cookie header on a bearer-authenticated response, got %v", setCookie)
	}
	if after := countSessionRows(); after != 0 {
		t.Errorf("expected zero session rows after a bearer-authenticated request (bearer auth must never write the session store), got %d", after)
	}
}

// TestRequireAdapterTokenOrSessionCookieSessionResolvesPlayerID confirms the
// pre-existing cookie-session branch (the early return at the top of
// RequireAdapterTokenOrSession) is completely unaffected by this fix: a
// request carrying a valid session cookie and no Authorization header still
// resolves the correct player id through PlayerID, exactly as it did through
// a direct sessions.GetString call before this change.
func TestRequireAdapterTokenOrSessionCookieSessionResolvesPlayerID(t *testing.T) {
	queries, _ := newAdapterTestQueries(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}

	sessions := scs.New()
	middleware := RequireAdapterTokenOrSession(sessions, queries)
	var seenPlayerID string
	mux := http.NewServeMux()
	mux.Handle("/api/test", middleware(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seenPlayerID = PlayerID(r, sessions)
		w.WriteHeader(http.StatusOK)
	})))
	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	defer srv.Close()

	cookie := seedCookieSession(t, sessions, player.ID)

	req, _ := http.NewRequest(http.MethodGet, srv.URL+"/api/test", nil)
	req.AddCookie(cookie)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("GET: %v", err)
	}
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200, got %d", resp.StatusCode)
	}
	if seenPlayerID != player.ID {
		t.Errorf("expected downstream handler to see player ID %q via the cookie session, got %q", player.ID, seenPlayerID)
	}
}

// TestRequireAdapterTokenOrSessionCookiePrecedesBearerToken confirms the
// existing precedence rule -- the early return at the top of
// RequireAdapterTokenOrSession, untouched by this fix -- still holds after
// this change: a request carrying both a valid cookie session and a valid
// bearer token resolves the cookie session's player id, never reaching the
// bearer-token validation/context-setting branch below it.
func TestRequireAdapterTokenOrSessionCookiePrecedesBearerToken(t *testing.T) {
	queries, _ := newAdapterTestQueries(t)
	cookiePlayer, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "cookie-player", DiscordID: "d-1", Username: "cookie-tester"})
	if err != nil {
		t.Fatalf("CreatePlayer (cookie): %v", err)
	}
	bearerPlayer, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "bearer-player", DiscordID: "d-2", Username: "bearer-tester"})
	if err != nil {
		t.Fatalf("CreatePlayer (bearer): %v", err)
	}
	raw, hash, err := GenerateAdapterToken()
	if err != nil {
		t.Fatalf("GenerateAdapterToken: %v", err)
	}
	if _, err := queries.CreateAdapterToken(t.Context(), db.CreateAdapterTokenParams{TokenHash: hash, PlayerID: bearerPlayer.ID, Label: "test", GameID: "minecraft"}); err != nil {
		t.Fatalf("CreateAdapterToken: %v", err)
	}

	sessions := scs.New()
	middleware := RequireAdapterTokenOrSession(sessions, queries)
	var seenPlayerID string
	mux := http.NewServeMux()
	mux.Handle("/api/test", middleware(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seenPlayerID = PlayerID(r, sessions)
		w.WriteHeader(http.StatusOK)
	})))
	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	defer srv.Close()

	cookie := seedCookieSession(t, sessions, cookiePlayer.ID)

	req, _ := http.NewRequest(http.MethodGet, srv.URL+"/api/test", nil)
	req.AddCookie(cookie)
	req.Header.Set("Authorization", "Bearer "+raw)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("GET: %v", err)
	}
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200, got %d", resp.StatusCode)
	}
	if seenPlayerID != cookiePlayer.ID {
		t.Errorf("expected the cookie session's player id %q to win over the bearer token's %q, got %q", cookiePlayer.ID, bearerPlayer.ID, seenPlayerID)
	}
}
