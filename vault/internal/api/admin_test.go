package api

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"

	"github.com/alexedwards/scs/v2"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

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
	router := NewAdminRouter(Dependencies{
		Sessions:       sessions,
		Queries:        queries,
		DB:             sqlDB,
		AdminAllowlist: allowlist,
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
