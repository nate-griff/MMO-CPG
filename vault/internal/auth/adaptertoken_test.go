package auth

import (
	"database/sql"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"

	"github.com/alexedwards/scs/v2"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

func newAdapterTestQueries(t *testing.T) *db.Queries {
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
	queries := newAdapterTestQueries(t)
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
	queries := newAdapterTestQueries(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	raw, hash, err := GenerateAdapterToken()
	if err != nil {
		t.Fatalf("GenerateAdapterToken: %v", err)
	}
	if _, err := queries.CreateAdapterToken(t.Context(), db.CreateAdapterTokenParams{TokenHash: hash, PlayerID: player.ID, Label: "test"}); err != nil {
		t.Fatalf("CreateAdapterToken: %v", err)
	}

	sessions := scs.New()
	middleware := RequireAdapterTokenOrSession(sessions, queries)
	var seenPlayerID string
	mux := http.NewServeMux()
	mux.Handle("/api/test", middleware(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seenPlayerID = sessions.GetString(r.Context(), SessionKeyPlayerID)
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
	queries := newAdapterTestQueries(t)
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
