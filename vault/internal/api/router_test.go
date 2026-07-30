package api

import (
	"database/sql"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"

	"github.com/alexedwards/scs/v2"
	"golang.org/x/oauth2"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
	"github.com/nate-griff/MMO-CPG/vault/web"
)

func newTestRouter(t *testing.T) (http.Handler, *scs.SessionManager, *db.Queries) {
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

	queries := db.New(sqlDB)
	sessions := scs.New()

	authHandlers := auth.NewHandlers(&oauth2.Config{}, sessions, queries)
	router := NewRouter(Dependencies{
		Auth:           authHandlers,
		Sessions:       sessions,
		Queries:        queries,
		StaticHandler:  NewStaticHandler(web.FS),
	})
	return router, sessions, queries
}

func TestHealthz(t *testing.T) {
	router, _, _ := newTestRouter(t)
	req := httptest.NewRequest(http.MethodGet, "/healthz", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d", rec.Code)
	}
}

func TestApiMeRequiresSession(t *testing.T) {
	router, _, _ := newTestRouter(t)
	req := httptest.NewRequest(http.MethodGet, "/api/players/me", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 without session, got %d", rec.Code)
	}
}

// seedSession drives a LoadAndSave-wrapped handler to produce a real session
// cookie for player, without going through the full Discord OAuth flow
// (that round trip is already covered by internal/auth's own tests).
func seedSession(t *testing.T, sessions *scs.SessionManager, playerID string) *http.Cookie {
	t.Helper()
	seed := sessions.LoadAndSave(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sessions.Put(r.Context(), auth.SessionKeyPlayerID, playerID)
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

func TestApiMeReturnsPlayerWhenLoggedIn(t *testing.T) {
	router, sessions, queries := newTestRouter(t)

	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{
		ID:        "player-1",
		DiscordID: "discord-1",
		Username:  "tester",
	})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodGet, "/api/players/me", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
}

func TestMyItemsReturnsEmptyArrayForFreshPlayer(t *testing.T) {
	router, sessions, queries := newTestRouter(t)

	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{
		ID:        "player-1",
		DiscordID: "discord-1",
		Username:  "tester",
	})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodGet, "/api/players/me/items", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	if strings.TrimSpace(rec.Body.String()) != "[]" {
		t.Fatalf("expected body '[]', got %q", rec.Body.String())
	}
}

func TestStaticFallbackServesIndexHTML(t *testing.T) {
	router, _, _ := newTestRouter(t)
	req := httptest.NewRequest(http.MethodGet, "/some/spa/route", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d", rec.Code)
	}
	if !strings.Contains(rec.Body.String(), "MMO CPG") {
		t.Fatalf("expected index.html content, got %q", rec.Body.String())
	}
}
