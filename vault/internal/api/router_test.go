package api

import (
	"database/sql"
	"encoding/json"
	"fmt"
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
	// concurrencyDsnPragmas (sessions_concurrency_test.go) duplicates
	// cmd/vault/main.go's dsnPragmas constant -- see that constant's own
	// comment for why this can't just import main.go's copy. Using it here
	// too (rather than a second, separately-drifting copy) is exactly
	// Should-fix #3: this harness previously opened with no DSN pragmas at
	// all, silently leaving foreign_keys at SQLite's default of OFF even
	// though the comment below claimed to mirror main.go's connection setup.
	// The load-bearing gap was foreign_keys: canonical_items.owner_id,
	// adapter_tokens.player_id, and checkout_sessions.player_id are all
	// `REFERENCES players(id)`, so a handler writing an unresolvable player
	// id used to pass every test built on this harness and only 500 in
	// production -- exactly the green-CI/broken-live gap issues #73 and #88
	// slipped through (see TestNewTestRouterEnforcesForeignKeys below, which
	// proves this harness now actually catches it).
	sqlDB, err := sql.Open("sqlite", path+concurrencyDsnPragmas)
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	t.Cleanup(func() { sqlDB.Close() })
	// SetMaxOpenConns(1) below deliberately does NOT mirror current
	// production, which now runs maxOpenConns=10 (cmd/vault/main.go) --
	// it intentionally keeps the *old*, pre-issue-#86 single-connection
	// config for the many tests in this file that don't care about real
	// concurrency: without it, this DB pool can open more than one physical
	// connection under concurrent load, and concurrent writers each holding
	// their own connection produce genuine SQLITE_BUSY ("database is
	// locked") errors that a single-connection pool (via serialized access,
	// not real parallelism) never sees. Tests that specifically need
	// today's multi-connection behavior use newMultiConnTestRouter
	// (sessions_concurrency_test.go) instead, which mirrors maxOpenConns=10
	// exactly. Tests in this file that merely drive the router concurrently
	// without meaning to exercise that difference still get it for free by
	// running under the same tighter envelope, rather than "finding" bugs
	// that only exist because the test itself under-constrained the pool.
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
	})
	return router, sessions, queries, sqlDB
}

// TestNewTestRouterEnforcesForeignKeys is Should-fix #3: newTestRouter's own
// comment used to claim it mirrors cmd/vault/main.go's connection setup while
// actually opening with no DSN pragmas at all, silently leaving SQLite's
// foreign_keys enforcement at its default of OFF. canonical_items.owner_id,
// adapter_tokens.player_id, and checkout_sessions.player_id are all
// `REFERENCES players(id)`, so a handler that writes an unresolvable player
// id would pass every test built on this harness and only fail live -- this
// is exactly the green-CI/broken-live gap issues #73 and #88 slipped through.
// This test proves the harness now actually enforces it, the same way
// main.go itself reads back journal_mode rather than trusting the DSN string
// blindly (see that function's comment) instead of just asserting it from
// the DSN string here.
func TestNewTestRouterEnforcesForeignKeys(t *testing.T) {
	_, _, _, sqlDB := newTestRouter(t)
	_, err := sqlDB.Exec(`INSERT INTO canonical_items
		(id, owner_id, category, subcategory, tier, stats_json, origin_game, origin_item_id, tags_json, vault_state)
		VALUES ('orphan-item', 'no-such-player', 'Weapon', 'Sword', 1, '{}', 'minecraft', 'minecraft:diamond_sword', '[]', 'Stored')`)
	if err == nil {
		t.Fatal("expected inserting a canonical_items row with a nonexistent owner_id to fail under foreign_keys=on, but it succeeded")
	}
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

// TestOversizedRequestBodyIsRejected is issue #110's regression test for
// limitRequestBody/maxRequestBodyBytes: before this fix, no handler in this
// package bounded how much of a request body it would read, so a body larger
// than maxRequestBodyBytes must now fail the read itself (surfacing as
// Import's own "invalid request body" 400, the same as any other malformed
// body -- see TestImportRejectsMalformedAndWrongTypedJSONBodies) instead of
// being buffered into memory in full. The import endpoint is used here
// because it's the endpoint issue #110 named directly, but the limit itself
// is global router middleware (see limitRequestBody's own comment in
// router.go), not anything specific to Import.
func TestOversizedRequestBodyIsRejected(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	cookie := seedSession(t, sessions, player.ID)

	// One byte over the limit and not valid JSON at all -- deliberately: the
	// point is that the *read* must fail before json.Decode ever gets far
	// enough to care what the bytes contain.
	oversized := strings.Repeat("a", int(maxRequestBodyBytes)+1)
	req := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", strings.NewReader(oversized))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for a body over maxRequestBodyBytes, got %d: %s", rec.Code, rec.Body.String())
	}
	if got := countOwnedItems(t, sqlDB, player.ID); got != 0 {
		t.Fatalf("a rejected oversized body must not mint anything, found %d row(s)", got)
	}
}

// TestRequestBodyUnderLimitStillSucceeds is the other half of #110's fix: a
// large-but-within-cap body must be processed normally, proving
// maxRequestBodyBytes isn't so tight that it clips a legitimate request --
// only a body that actually exceeds it (TestOversizedRequestBodyIsRejected)
// should ever fail because of this limit.
func TestRequestBodyUnderLimitStillSucceeds(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	cookie := seedSession(t, sessions, player.ID)

	// A real, valid import request padded out with an unrelated large field
	// (which json.Decode simply ignores, since the target struct has no
	// "padding" field) to land comfortably under maxRequestBodyBytes but
	// still far larger than any real payload this endpoint would ever see.
	padding := strings.Repeat("a", int(maxRequestBodyBytes)-512)
	body := fmt.Sprintf(`{"gameId":"minecraft","items":[{"nativeItemId":"minecraft:cobblestone","quantity":1}],"padding":%q}`, padding)
	req := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", strings.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 for a body under maxRequestBodyBytes, got %d: %s", rec.Code, rec.Body.String())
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

func TestStaticFallbackHandlesAnEmptyPath(t *testing.T) {
	router, _, _, _ := newTestRouter(t)
	req := httptest.NewRequest(http.MethodGet, "/", nil)
	req.URL.Path = ""
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), "MMO CPG") {
		t.Fatalf("expected index.html, got %d: %q", rec.Code, rec.Body.String())
	}
}

// A game asks for its own names, so that its screen can draw each item.
func TestMyItemsNamesItemsForTheAskingGame(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{
		ID: "player-1", DiscordID: "discord-1", Username: "tester",
	})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	const insertItem = `
		INSERT INTO canonical_items
			(id, owner_id, category, subcategory, tier, stats_json, origin_game, origin_item_id, tags_json, material)
		VALUES (?, ?, ?, ?, 4, '{}', 'minecraft', ?, '[]', ?)`
	for _, seed := range [][]any{
		{"item-sword", "Weapon", "Sword", "sword-1", "Iron"},
		{"item-odd", "Weapon", "Nonsense", "odd-1", "Iron"},
	} {
		if _, err := sqlDB.Exec(insertItem, seed[0], player.ID, seed[1], seed[2], seed[3], seed[4]); err != nil {
			t.Fatalf("seeding %v: %v", seed[0], err)
		}
	}
	cookie := seedSession(t, sessions, player.ID)

	names := func(path string) map[string]any {
		t.Helper()
		req := httptest.NewRequest(http.MethodGet, path, nil)
		req.AddCookie(cookie)
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("%s: expected 200, got %d: %s", path, rec.Code, rec.Body.String())
		}
		var got []map[string]any
		if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
			t.Fatalf("unmarshalling %q: %v", rec.Body.String(), err)
		}
		out := map[string]any{}
		for _, item := range got {
			out[item["id"].(string)] = item["nativeItemId"]
		}
		return out
	}

	got := names("/api/players/me/items?gameId=minecraft")
	if len(got) != 2 || got["item-sword"] != "minecraft:iron_sword" || got["item-odd"] != nil {
		t.Fatalf("expected the sword named and the other not, got %v", got)
	}
	if plain := names("/api/players/me/items"); plain["item-sword"] != nil {
		t.Fatalf("expected no native ids without a game, got %v", plain)
	}
}
