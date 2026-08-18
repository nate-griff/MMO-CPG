package api

import (
	"database/sql"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"testing/fstest"

	"github.com/alexedwards/scs/v2"
	"golang.org/x/oauth2"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

func newTestRouter(t *testing.T) (http.Handler, *scs.SessionManager, *db.Queries, *sql.DB) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "test.db")
	sqlDB, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	t.Cleanup(func() { sqlDB.Close() })
	// Mirror cmd/vault/main.go's connection setup, including
	// SetMaxOpenConns(1) -- see reconcile.newTestQueries for why this isn't
	// incidental: without it, this DB pool can open more than one physical
	// connection under concurrent load, and concurrent writers each holding
	// their own connection produce genuine SQLITE_BUSY ("database is
	// locked") errors that the single-connection production config
	// (via serialized access, not real parallelism) never sees. Tests that
	// drive the router concurrently need to run under the same concurrency
	// envelope the server actually runs in, or they can "find" bugs that
	// only exist because the test itself under-constrained the pool.
	sqlDB.SetMaxOpenConns(1)
	if err := migrations.Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}

	queries := db.New(sqlDB)
	sessions := scs.New()

	authHandlers := auth.NewHandlers(&oauth2.Config{}, sessions, queries, sqlDB)
	// testFS stands in for the real dashboard build (vault/web, gitignored
	// build output) so this test suite never depends on an external build
	// artifact being present on disk. It only needs to prove NewStaticHandler's
	// fallback logic, not the real go:embed integration (CI covers that
	// separately by building the dashboard before running these tests).
	testFS := fstest.MapFS{
		"index.html": &fstest.MapFile{Data: []byte(`<!doctype html><title>MMO CPG</title>`)},
	}
	router := NewRouter(Dependencies{
		Auth:          authHandlers,
		Sessions:      sessions,
		Queries:       queries,
		DB:            sqlDB,
		StaticHandler: NewStaticHandler(testFS),
		AdminPort:     "8081",
	})
	return router, sessions, queries, sqlDB
}

func TestHealthz(t *testing.T) {
	router, _, _, _ := newTestRouter(t)
	req := httptest.NewRequest(http.MethodGet, "/healthz", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d", rec.Code)
	}
	if rec.Body.String() != "ok" {
		t.Fatalf("expected body %q, got %q", "ok", rec.Body.String())
	}
}

func TestApiMeRequiresSession(t *testing.T) {
	router, _, _, _ := newTestRouter(t)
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
	router, sessions, queries, _ := newTestRouter(t)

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
	router, sessions, queries, _ := newTestRouter(t)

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

// TestMyItemsReturnsSeededItems exercises ListItemsByOwner's multi-row scan
// path and CanonicalItemsFromDB's loop/multi-item conversion, which
// TestMyItemsReturnsEmptyArrayForFreshPlayer never touches. There's no
// generated CreateCanonicalItem query (sqlc only generates queries that were
// hand-written in db/queries.sql, and none insert into canonical_items), so
// rows are seeded with a raw INSERT matching the schema in
// internal/migrations/sql/00001_initial_schema.sql.
func TestMyItemsReturnsSeededItems(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)

	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{
		ID:        "player-1",
		DiscordID: "discord-1",
		Username:  "tester",
	})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}

	const insertItem = `
		INSERT INTO canonical_items
			(id, owner_id, category, subcategory, tier, stats_json, origin_game, origin_item_id, tags_json)
		VALUES (?, ?, ?, ?, ?, '{}', ?, ?, '[]')`
	if _, err := sqlDB.Exec(insertItem, "item-1", player.ID, "Weapon", "Sword", 1, "minecraft", "sword-1"); err != nil {
		t.Fatalf("seeding item 1: %v", err)
	}
	if _, err := sqlDB.Exec(insertItem, "item-2", player.ID, "Armor", "Shield", 2, "minecraft", "shield-1"); err != nil {
		t.Fatalf("seeding item 2: %v", err)
	}

	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodGet, "/api/players/me/items", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	var got []struct {
		Subcategory string `json:"subcategory"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("unmarshalling response %q: %v", rec.Body.String(), err)
	}
	if len(got) != 2 {
		t.Fatalf("expected 2 items, got %d: %s", len(got), rec.Body.String())
	}
	gotSubcategories := map[string]bool{got[0].Subcategory: true, got[1].Subcategory: true}
	if !gotSubcategories["Sword"] || !gotSubcategories["Shield"] {
		t.Fatalf("expected subcategories {Sword, Shield}, got %v", gotSubcategories)
	}
}

// TestMyItemsExcludesConsumedItems guards ListItemsByOwner's vault_state
// filter: a claimed item is marked Consumed by Reconcile and is permanently
// gone from the vault, so it must not resurface in "my items" (dashboard
// ItemsView and every in-game vault tab all read this same endpoint).
// Locked deliberately still surfaces (a stuck item is inaccessible, not
// gone), so this also checks that a non-Consumed non-Stored state isn't
// swept up by an over-broad filter.
func TestMyItemsExcludesConsumedItems(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)

	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{
		ID:        "player-1",
		DiscordID: "discord-1",
		Username:  "tester",
	})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}

	const insertItem = `
		INSERT INTO canonical_items
			(id, owner_id, category, subcategory, tier, stats_json, origin_game, origin_item_id, tags_json, vault_state)
		VALUES (?, ?, ?, ?, ?, '{}', ?, ?, '[]', ?)`
	if _, err := sqlDB.Exec(insertItem, "item-stored", player.ID, "Weapon", "Sword", 1, "minecraft", "sword-1", "Stored"); err != nil {
		t.Fatalf("seeding stored item: %v", err)
	}
	if _, err := sqlDB.Exec(insertItem, "item-consumed", player.ID, "Weapon", "Bow", 1, "minecraft", "bow-1", "Consumed"); err != nil {
		t.Fatalf("seeding consumed item: %v", err)
	}
	if _, err := sqlDB.Exec(insertItem, "item-locked", player.ID, "Weapon", "Axe", 1, "minecraft", "axe-1", "Locked"); err != nil {
		t.Fatalf("seeding locked item: %v", err)
	}

	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodGet, "/api/players/me/items", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	var got []struct {
		Subcategory string `json:"subcategory"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("unmarshalling response %q: %v", rec.Body.String(), err)
	}
	if len(got) != 2 {
		t.Fatalf("expected 2 items (Stored + Locked, Consumed excluded), got %d: %s", len(got), rec.Body.String())
	}
	gotSubcategories := map[string]bool{got[0].Subcategory: true, got[1].Subcategory: true}
	if !gotSubcategories["Sword"] || !gotSubcategories["Axe"] {
		t.Fatalf("expected subcategories {Sword, Axe}, got %v", gotSubcategories)
	}
	if gotSubcategories["Bow"] {
		t.Fatalf("Consumed item leaked into response: %s", rec.Body.String())
	}
}

func TestAdminPortRequiresSession(t *testing.T) {
	router, _, _, _ := newTestRouter(t)
	req := httptest.NewRequest(http.MethodGet, "/api/admin-port", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 without session, got %d", rec.Code)
	}
}

// TestAdminPortReturnsConfiguredPort guards the one real reason
// GET /api/admin-port exists: ADMIN_PORT is operator-configurable and the
// SPA is a static build baked into the binary, so it can't know the
// configured port at build time. This confirms the endpoint echoes back
// whatever Dependencies.AdminPort was wired up with, not a hardcoded value.
func TestAdminPortReturnsConfiguredPort(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{
		ID:        "player-1",
		DiscordID: "discord-1",
		Username:  "tester",
	})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodGet, "/api/admin-port", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	var body struct {
		Port string `json:"port"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil {
		t.Fatalf("unmarshalling response %q: %v", rec.Body.String(), err)
	}
	if body.Port != "8081" {
		t.Fatalf("expected port %q, got %q", "8081", body.Port)
	}
}

func TestStaticFallbackServesIndexHTML(t *testing.T) {
	router, _, _, _ := newTestRouter(t)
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
