package api

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"testing/fstest"

	"github.com/alexedwards/scs/v2"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

// adminTestFS stands in for the real admin dashboard build (vault/webadmin,
// gitignored build output), the same way router_test.go's testFS stands in
// for vault/web -- distinguishable content ("MMO CPG Admin" vs "MMO CPG")
// lets TestAdminStaticHandlerServesAdminBundleNotPlayerBundle and
// TestPlayerStaticHandlerNeverServesAdminContent prove the two trees are
// genuinely isolated, not just conventionally different.
var adminTestFS = fstest.MapFS{
	"index.html": &fstest.MapFile{Data: []byte(`<!doctype html><title>MMO CPG Admin</title>`)},
}

func newTestAdminRouter(t *testing.T, allowlist map[string]struct{}) (http.Handler, *scs.SessionManager, *db.Queries) {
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
	// NewDiscordOAuthConfig (not a bare &oauth2.Config{}) so the login route
	// test below has a real AuthURL to assert against -- a zero-value
	// oauth2.Config has an empty Endpoint, which would make Login redirect
	// to a relative "/auth/discord/?..." path instead of Discord's real
	// authorize URL, silently passing a test that should catch a
	// misconfigured redirect.
	adminAuthHandlers := auth.NewHandlers(auth.NewDiscordOAuthConfig("test-client-id", "test-client-secret", "http://admin.example.com"), sessions, queries, sqlDB)
	router := NewAdminRouter(Dependencies{
		Sessions:           sessions,
		Queries:            queries,
		DB:                 sqlDB,
		AdminAllowlist:     allowlist,
		AdminAuth:          adminAuthHandlers,
		AdminStaticHandler: NewStaticHandler(adminTestFS),
	})
	return router, sessions, queries
}

func TestAdminEconomyConfigRequiresSession(t *testing.T) {
	router, _, _ := newTestAdminRouter(t, map[string]struct{}{"admin_user": {}})
	req := httptest.NewRequest(http.MethodGet, "/admin/economy-config", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 without session, got %d", rec.Code)
	}
}

func TestAdminEconomyConfigRejectsNonAdmin(t *testing.T) {
	router, sessions, queries := newTestAdminRouter(t, map[string]struct{}{"discord-admin": {}})
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-regular", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodGet, "/admin/economy-config", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusForbidden {
		t.Fatalf("expected 403 for non-admin, got %d", rec.Code)
	}
}

func TestAdminGetAndPutEconomyConfig(t *testing.T) {
	router, sessions, queries := newTestAdminRouter(t, map[string]struct{}{"discord-admin": {}})
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-admin", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	getReq := httptest.NewRequest(http.MethodGet, "/admin/economy-config", nil)
	getReq.AddCookie(cookie)
	getRec := httptest.NewRecorder()
	router.ServeHTTP(getRec, getReq)
	if getRec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", getRec.Code, getRec.Body.String())
	}

	body, _ := json.Marshal(map[string]int64{
		"startingSlots":     10,
		"slotsPerBand":      2,
		"bandBaseCost":      20,
		"bandGrowthPercent": 10,
		"maxSlots":          500,
	})
	putReq := httptest.NewRequest(http.MethodPut, "/admin/economy-config", bytes.NewReader(body))
	putReq.AddCookie(cookie)
	putRec := httptest.NewRecorder()
	router.ServeHTTP(putRec, putReq)
	if putRec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", putRec.Code, putRec.Body.String())
	}

	cfg, err := queries.GetEconomyConfig(t.Context())
	if err != nil {
		t.Fatalf("GetEconomyConfig: %v", err)
	}
	if cfg.StartingSlots != 10 || cfg.SlotsPerBand != 2 || cfg.BandBaseCost != 20 || cfg.BandGrowthPercent != 10 || cfg.MaxSlots != 500 {
		t.Errorf("economy config not updated as expected: %+v", cfg)
	}
}

func TestAdminPutEconomyConfigRejectsInvalidValues(t *testing.T) {
	router, sessions, queries := newTestAdminRouter(t, map[string]struct{}{"discord-admin": {}})
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-admin", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]int64{
		"startingSlots":     10,
		"slotsPerBand":      2,
		"bandBaseCost":      20,
		"bandGrowthPercent": 10,
		"maxSlots":          5, // less than startingSlots — invalid
	})
	req := httptest.NewRequest(http.MethodPut, "/admin/economy-config", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400, got %d: %s", rec.Code, rec.Body.String())
	}
}

// TestAdminLoginRouteReachableWithoutSession guards the core requirement of
// the admin surface's own OAuth flow: /auth/discord/login must be reachable
// with zero session cookie (a browser visiting the admin hostname for the
// first time has no cookie for that hostname at all) and must NOT be gated
// behind RequireSession/RequireAdmin the way /admin/* routes are -- a
// player has no session yet at this point in the OAuth dance. A successful
// wiring redirects (302) to Discord's own authorize URL rather than 401ing.
func TestAdminLoginRouteReachableWithoutSession(t *testing.T) {
	router, _, _ := newTestAdminRouter(t, map[string]struct{}{})
	req := httptest.NewRequest(http.MethodGet, "/auth/discord/login", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusFound {
		t.Fatalf("expected 302 redirect to discord, got %d: %s", rec.Code, rec.Body.String())
	}
	loc := rec.Header().Get("Location")
	if !strings.Contains(loc, "discord.com") {
		t.Fatalf("expected redirect Location to point at discord.com, got %q", loc)
	}
}

// TestAdminLogoutRouteReachableWithoutSession mirrors the player router's
// /auth/logout wiring (unauthenticated, since logging out an already-empty
// session is a no-op, not an error).
func TestAdminLogoutRouteReachableWithoutSession(t *testing.T) {
	router, _, _ := newTestAdminRouter(t, map[string]struct{}{})
	req := httptest.NewRequest(http.MethodPost, "/auth/logout", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusNoContent {
		t.Fatalf("expected 204, got %d: %s", rec.Code, rec.Body.String())
	}
}

// TestAdminStaticFallbackServesAdminBundleNotPlayerBundle guards the second
// go:embed tree wired into NewAdminRouter via deps.AdminStaticHandler: an
// unmatched path (here "/", the SPA's own entry point) must fall back to
// the admin bundle specifically, not deps.StaticHandler's player bundle --
// the two Dependencies fields are deliberately distinct http.Handlers so a
// caller can't accidentally wire the same embedded filesystem into both
// routers.
func TestAdminStaticFallbackServesAdminBundleNotPlayerBundle(t *testing.T) {
	router, _, _ := newTestAdminRouter(t, map[string]struct{}{})
	req := httptest.NewRequest(http.MethodGet, "/", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	if !strings.Contains(rec.Body.String(), "MMO CPG Admin") {
		t.Fatalf("expected the admin bundle's content, got %q", rec.Body.String())
	}
	if strings.Contains(rec.Body.String(), "<title>MMO CPG</title>") {
		t.Fatalf("player bundle content leaked into the admin static fallback: %q", rec.Body.String())
	}
}

// TestPlayerStaticHandlerNeverServesAdminContent is the mirror image of the
// test above, exercised through NewRouter (see router_test.go's
// newTestRouter): the player-facing router's static fallback must never
// serve anything from the admin bundle, even for a path shaped like the
// admin SPA's own entry point.
func TestPlayerStaticHandlerNeverServesAdminContent(t *testing.T) {
	router, _, _, _ := newTestRouter(t)
	for _, path := range []string{"/", "/admin", "/admin.html", "/admin/", "/some/spa/route"} {
		req := httptest.NewRequest(http.MethodGet, path, nil)
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, req)
		if strings.Contains(rec.Body.String(), "MMO CPG Admin") {
			t.Fatalf("admin bundle content leaked into player static handler at %q: %q", path, rec.Body.String())
		}
	}
}
