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
