package auth

import (
	"database/sql"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"path/filepath"
	"testing"

	"github.com/alexedwards/scs/v2"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

func newAdminTestQueries(t *testing.T) *db.Queries {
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
	// TestNewAdminTestQueriesEnforcesForeignKeys below.
	sqlDB, err := sql.Open("sqlite", path+concurrencyDsnPragmas)
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	t.Cleanup(func() { sqlDB.Close() })
	if err := migrations.Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}
	return db.New(sqlDB)
}

// TestNewAdminTestQueriesEnforcesForeignKeys proves newAdminTestQueries now
// genuinely enforces foreign keys, the same way
// api.TestNewTestRouterEnforcesForeignKeys and
// reconcile.TestNewTestQueriesEnforcesForeignKeys do for their own harnesses.
func TestNewAdminTestQueriesEnforcesForeignKeys(t *testing.T) {
	queries := newAdminTestQueries(t)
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

func TestRequireAdminRejectsPlayerNotOnAllowlist(t *testing.T) {
	queries := newAdminTestQueries(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-regular", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}

	sessions := scs.New()
	allowlist := map[string]struct{}{"discord-admin": {}}
	middleware := RequireAdmin(sessions, queries, allowlist)

	mux := http.NewServeMux()
	nextCalled := false
	mux.HandleFunc("/setup", func(w http.ResponseWriter, r *http.Request) {
		sessions.Put(r.Context(), SessionKeyPlayerID, player.ID)
	})
	mux.Handle("/admin", middleware(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		nextCalled = true
	})))
	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	defer srv.Close()

	jar, _ := cookiejar.New(nil)
	client := &http.Client{Jar: jar}

	resp, _ := client.Get(srv.URL + "/setup")
	resp.Body.Close()
	resp, err = client.Get(srv.URL + "/admin")
	if err != nil {
		t.Fatalf("GET /admin: %v", err)
	}
	resp.Body.Close()

	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("expected 403, got %d", resp.StatusCode)
	}
	if nextCalled {
		t.Fatal("next handler should not run for a player not on the allowlist")
	}
}

func TestRequireAdminAllowsPlayerOnAllowlist(t *testing.T) {
	queries := newAdminTestQueries(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-admin", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}

	sessions := scs.New()
	allowlist := map[string]struct{}{"discord-admin": {}}
	middleware := RequireAdmin(sessions, queries, allowlist)

	mux := http.NewServeMux()
	nextCalled := false
	mux.HandleFunc("/setup", func(w http.ResponseWriter, r *http.Request) {
		sessions.Put(r.Context(), SessionKeyPlayerID, player.ID)
	})
	mux.Handle("/admin", middleware(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		nextCalled = true
		w.WriteHeader(http.StatusOK)
	})))
	srv := httptest.NewServer(sessions.LoadAndSave(mux))
	defer srv.Close()

	jar, _ := cookiejar.New(nil)
	client := &http.Client{Jar: jar}

	resp, _ := client.Get(srv.URL + "/setup")
	resp.Body.Close()
	resp, err = client.Get(srv.URL + "/admin")
	if err != nil {
		t.Fatalf("GET /admin: %v", err)
	}
	resp.Body.Close()

	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200, got %d", resp.StatusCode)
	}
	if !nextCalled {
		t.Fatal("next handler should run for a player on the allowlist")
	}
}
