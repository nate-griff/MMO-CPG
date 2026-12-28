package api

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/alexedwards/scs/v2"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// seedServer registers a Minecraft server and returns its secret.
func seedServer(t *testing.T, queries *db.Queries, id string) string {
	t.Helper()
	raw, hash, err := auth.GenerateAdapterToken()
	if err != nil {
		t.Fatalf("GenerateAdapterToken: %v", err)
	}
	if _, err := queries.CreateGameServer(t.Context(), db.CreateGameServerParams{
		ID: id, Name: "Server " + id, GameID: "minecraft", SecretHash: hash,
	}); err != nil {
		t.Fatalf("CreateGameServer: %v", err)
	}
	return raw
}

func seedGrant(t *testing.T, sqlDB *sql.DB, serverID, playerID string) {
	t.Helper()
	if _, err := sqlDB.Exec(
		`INSERT INTO server_grants (server_id, player_id, subject_id, subject_name) VALUES (?, ?, ?, ?)`,
		serverID, playerID, "uuid-"+playerID, "mc-"+playerID,
	); err != nil {
		t.Fatalf("seeding approval: %v", err)
	}
}

// asServer sends a request as a game server, for playerID unless it is empty.
func asServer(router http.Handler, method, path, body, secret, playerID string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(method, path, bytes.NewBufferString(body))
	req.Header.Set("Authorization", "Server "+secret)
	if playerID != "" {
		req.Header.Set("X-Vault-Player", playerID)
	}
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	return rec
}

func wantStatus(t *testing.T, what string, rec *httptest.ResponseRecorder, want int) {
	t.Helper()
	if rec.Code != want {
		t.Errorf("%s: expected %d, got %d: %s", what, want, rec.Code, rec.Body.String())
	}
}

func TestServerActsOnlyForPlayersWhoApprovedIt(t *testing.T) {
	router, _, queries, sqlDB := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	seedPlayer(t, queries, "player-2")
	secret := seedServer(t, queries, "s1")
	other := seedServer(t, queries, "s2")
	seedGrant(t, sqlDB, "s1", "player-1")

	const items = "/api/players/me/items"
	wantStatus(t, "approved player", asServer(router, "GET", items, "", secret, "player-1"), http.StatusOK)
	wantStatus(t, "no player", asServer(router, "GET", items, "", secret, ""), http.StatusForbidden)
	wantStatus(t, "another player", asServer(router, "GET", items, "", secret, "player-2"), http.StatusForbidden)
	wantStatus(t, "another server", asServer(router, "GET", items, "", other, "player-1"), http.StatusForbidden)
	wantStatus(t, "wrong secret", asServer(router, "GET", items, "", "0000", "player-1"), http.StatusUnauthorized)
	wantStatus(t, "empty secret", asServer(router, "GET", items, "", "", "player-1"), http.StatusUnauthorized)

	rec := asServer(router, "GET", "/api/players/me", "", secret, "player-1")
	var me struct {
		ID string `json:"id"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &me); err != nil || me.ID != "player-1" {
		t.Errorf("acting as %q (%v), want player-1", me.ID, err)
	}

	var unused int
	if err := sqlDB.QueryRow(
		`SELECT (SELECT COUNT(*) FROM game_servers WHERE id = 's1' AND last_used_at IS NULL)
		      + (SELECT COUNT(*) FROM server_grants WHERE last_used_at IS NULL)`,
	).Scan(&unused); err != nil || unused != 0 {
		t.Errorf("%d rows (%v) without a last use after a request", unused, err)
	}

	if _, err := sqlDB.Exec(`UPDATE game_servers SET revoked_at = CURRENT_TIMESTAMP WHERE id = 's1'`); err != nil {
		t.Fatalf("revoking: %v", err)
	}
	wantStatus(t, "revoked server", asServer(router, "GET", items, "", secret, "player-1"), http.StatusUnauthorized)
}

func TestServerCredentialsAndTokensDoNotMix(t *testing.T) {
	router, _, queries, sqlDB := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	seedPlayer(t, queries, "player-2")
	secret := seedServer(t, queries, "s1")
	seedGrant(t, sqlDB, "s1", "player-1")
	token, _ := seedToken(t, queries, "player-2")

	wantStatus(t, "secret as a token", do(router, "GET", "/api/players/me", "", secret, nil), http.StatusUnauthorized)
	wantStatus(t, "token as a secret", asServer(router, "GET", "/api/players/me", "", token, "player-2"), http.StatusUnauthorized)

	// The player header means nothing beside a token.
	req := httptest.NewRequest("GET", "/api/players/me", nil)
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("X-Vault-Player", "player-1")
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK || !bytes.Contains(rec.Body.Bytes(), []byte(`"id":"player-2"`)) {
		t.Errorf("token with a player header: got %d %s, want player-2", rec.Code, rec.Body.String())
	}
}

func TestServerApprovalEndsAfterNinetyIdleDays(t *testing.T) {
	for _, tc := range []struct {
		name     string
		lastUsed any
		want     int
	}{
		{"idle", "-91 days", http.StatusForbidden},
		{"in use", "-89 days", http.StatusOK},
		{"never used, old", nil, http.StatusForbidden},
	} {
		t.Run(tc.name, func(t *testing.T) {
			router, _, queries, sqlDB := newTestRouter(t)
			seedPlayer(t, queries, "player-1")
			secret := seedServer(t, queries, "s1")
			seedGrant(t, sqlDB, "s1", "player-1")
			if _, err := sqlDB.Exec(
				`UPDATE server_grants SET created_at = datetime('now', '-200 days'), last_used_at = datetime('now', ?)`, tc.lastUsed,
			); err != nil {
				t.Fatalf("ageing approval: %v", err)
			}
			wantStatus(t, tc.name, asServer(router, "GET", "/api/players/me/items", "", secret, "player-1"), tc.want)
		})
	}
}

func TestServerCannotUseDashboardRoutes(t *testing.T) {
	router, _, queries, sqlDB := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	secret := seedServer(t, queries, "s1")
	seedGrant(t, sqlDB, "s1", "player-1")
	for _, path := range []string{
		"/api/players/me/link-device",
		"/api/players/me/adapter-tokens/revoke",
		"/api/players/me/vault-capacity/purchase",
	} {
		wantStatus(t, path, asServer(router, "POST", path, `{"code":"x"}`, secret, "player-1"), http.StatusUnauthorized)
	}
	wantStatus(t, "preview", asServer(router, "POST", "/api/players/me/link-device/preview", `{"code":"x"}`, secret, "player-1"), http.StatusUnauthorized)
	wantStatus(t, "links", asServer(router, "GET", "/api/players/me/links", "", secret, "player-1"), http.StatusUnauthorized)
	wantStatus(t, "remove link", asServer(router, "DELETE", "/api/players/me/links/s1", "", secret, "player-1"), http.StatusUnauthorized)
}

func TestServerIsHeldToItsOwnGame(t *testing.T) {
	router, _, queries, sqlDB := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	secret := seedServer(t, queries, "s1")
	seedGrant(t, sqlDB, "s1", "player-1")
	wantStatus(t, "another game's shop",
		asServer(router, "POST", "/api/shop/stardew/buy", `{"subcategory":"Coal","quantity":1}`, secret, "player-1"),
		http.StatusForbidden)
}

func TestServerImportRecordsTheServer(t *testing.T) {
	router, queries, sqlDB, _, _ := newVouchedFixture(t)
	secret := seedServer(t, queries, "s1")
	seedGrant(t, sqlDB, "s1", "player-1")

	rec := asServer(router, "POST", "/api/players/me/items/import", importOneCoal, secret, "player-1")
	wantStatus(t, "import", rec, http.StatusOK)
	wantCoal(t, queries, map[string]int64{"server:s1": 1})

	rec = asServer(router, "POST", "/api/shop/minecraft/sell-direct", `{"nativeItemId":"minecraft:coal","quantity":1}`, secret, "player-1")
	wantStatus(t, "sell-direct", rec, http.StatusOK)
	wantTransaction(t, sqlDB, "shop_sell_direct", "server:s1")
}

func TestServerDatabaseFailureIsNotReportedAsABadSecret(t *testing.T) {
	router, _, queries, sqlDB := newTestRouter(t)
	secret := seedServer(t, queries, "s1")

	// A fault only once the server is known.
	if _, err := sqlDB.Exec(`DROP TABLE server_grants`); err != nil {
		t.Fatalf("DROP TABLE: %v", err)
	}
	wantStatus(t, "approval lookup", asServer(router, "GET", "/api/players/me", "", secret, "player-1"), http.StatusInternalServerError)
	sqlDB.Close()
	wantStatus(t, "server lookup", asServer(router, "GET", "/api/players/me", "", secret, "player-1"), http.StatusInternalServerError)
}

// newServerAdmin adds the admin site to the same vault as router, and returns
// a cookie for an administrator.
func newServerAdmin(t *testing.T, sessions *scs.SessionManager, queries *db.Queries, sqlDB *sql.DB) (http.Handler, *http.Cookie) {
	t.Helper()
	seedPlayer(t, queries, "admin")
	admin := NewAdminRouter(Dependencies{
		Sessions: sessions, Queries: queries, DB: sqlDB,
		AdminAllowlist: map[string]struct{}{"d-admin": {}},
		AdminAuth:      auth.NewHandlers(auth.NewDiscordOAuthConfig("id", "secret", "http://admin.example.com"), sessions, queries, sqlDB),
	})
	return admin, seedSession(t, sessions, "admin")
}

func readSecret(t *testing.T, rec *httptest.ResponseRecorder) (id, secret string) {
	t.Helper()
	var got struct{ ID, Secret string }
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil || rec.Code != http.StatusOK || got.ID == "" || len(got.Secret) != 64 {
		t.Fatalf("expected an id and a secret, got %d %s", rec.Code, rec.Body.String())
	}
	return got.ID, got.Secret
}

func TestAdminManagesServers(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	admin, cookie := newServerAdmin(t, sessions, queries, sqlDB)

	id, secret := readSecret(t, do(admin, "POST", "/admin/servers", `{"name":" Survival ","gameId":"minecraft"}`, "", cookie))
	seedGrant(t, sqlDB, id, "player-1")
	wantStatus(t, "new secret", asServer(router, "GET", "/api/players/me", "", secret, "player-1"), http.StatusOK)

	list := do(admin, "GET", "/admin/servers", "", "", cookie)
	var servers []map[string]any
	if err := json.Unmarshal(list.Body.Bytes(), &servers); err != nil || len(servers) != 1 {
		t.Fatalf("list: %v %s", err, list.Body.String())
	}
	if servers[0]["id"] != id || servers[0]["name"] != "Survival" || servers[0]["gameId"] != "minecraft" {
		t.Errorf("listed server = %v", servers[0])
	}
	hash := auth.HashAdapterToken(secret)
	if body := list.Body.String(); bytes.Contains([]byte(body), []byte(secret)) || bytes.Contains([]byte(body), []byte(hash)) {
		t.Error("the list gives away a secret or its hash")
	}

	_, rotated := readSecret(t, do(admin, "POST", "/admin/servers/"+id+"/rotate", "", "", cookie))
	wantStatus(t, "old secret after rotate", asServer(router, "GET", "/api/players/me", "", secret, "player-1"), http.StatusUnauthorized)
	wantStatus(t, "new secret after rotate", asServer(router, "GET", "/api/players/me", "", rotated, "player-1"), http.StatusOK)

	wantStatus(t, "revoke", do(admin, "POST", "/admin/servers/"+id+"/revoke", "", "", cookie), http.StatusOK)
	wantStatus(t, "secret after revoke", asServer(router, "GET", "/api/players/me", "", rotated, "player-1"), http.StatusUnauthorized)
	var live int
	if err := sqlDB.QueryRow(`SELECT COUNT(*) FROM server_grants WHERE revoked_at IS NULL`).Scan(&live); err != nil || live != 0 {
		t.Errorf("%d approvals (%v) outlived the server", live, err)
	}
	wantStatus(t, "rotate a revoked server", do(admin, "POST", "/admin/servers/"+id+"/rotate", "", "", cookie), http.StatusNotFound)
	wantStatus(t, "revoke twice", do(admin, "POST", "/admin/servers/"+id+"/revoke", "", "", cookie), http.StatusNotFound)
}

func TestAdminRefusesServersWithoutAUsableName(t *testing.T) {
	_, sessions, queries, sqlDB := newTestRouter(t)
	admin, cookie := newServerAdmin(t, sessions, queries, sqlDB)
	for _, body := range []string{
		`{"name":"  ","gameId":"minecraft"}`,
		`{"name":"a\u202eb","gameId":"minecraft"}`,
		`{"name":"a\nb","gameId":"minecraft"}`,
		`{"name":"Survival","gameId":""}`,
		`nonsense`,
	} {
		wantStatus(t, body, do(admin, "POST", "/admin/servers", body, "", cookie), http.StatusBadRequest)
	}
}

func TestServersAreManagedByAdministratorsOnly(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	admin, _ := newServerAdmin(t, sessions, queries, sqlDB)
	seedPlayer(t, queries, "player-1")
	cookie := seedSession(t, sessions, "player-1")
	secret := seedServer(t, queries, "s1")
	for _, c := range []struct{ method, path string }{
		{"GET", "/admin/servers"}, {"POST", "/admin/servers"},
		{"POST", "/admin/servers/s1/rotate"}, {"POST", "/admin/servers/s1/revoke"},
	} {
		wantStatus(t, "player "+c.path, do(admin, c.method, c.path, `{}`, "", cookie), http.StatusForbidden)
		wantStatus(t, "server "+c.path, asServer(admin, c.method, c.path, `{}`, secret, ""), http.StatusUnauthorized)
	}
	// Nor are the routes on the players' site.
	if rec := do(router, "GET", "/admin/servers", "", "", cookie); bytes.Contains(rec.Body.Bytes(), []byte(`"s1"`)) {
		t.Error("the player site lists servers")
	}
}
