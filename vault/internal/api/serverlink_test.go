package api

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

const steve = "11111111-2222-3333-4444-555555555555"

// startServerLink asks for a code for a game account and returns it.
func startServerLink(t *testing.T, router http.Handler, secret, subjectID, subjectName string) string {
	t.Helper()
	rec := asServer(router, "POST", "/api/server/link/start",
		fmt.Sprintf(`{"subjectId":%q,"subjectName":%q}`, subjectID, subjectName), secret, "")
	var got struct {
		Code      string    `json:"code"`
		ExpiresAt time.Time `json:"expiresAt"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil || rec.Code != http.StatusOK || len(got.Code) != 16 {
		t.Fatalf("start: %d %s", rec.Code, rec.Body.String())
	}
	if left := time.Until(got.ExpiresAt); left < 9*time.Minute || left > 10*time.Minute {
		t.Errorf("code lasts %v, want 10 minutes", left)
	}
	return got.Code
}

func pollServer(router http.Handler, secret, code string) *httptest.ResponseRecorder {
	return asServer(router, "POST", "/api/server/link/poll", fmt.Sprintf(`{"code":%q}`, code), secret, "")
}

func confirmServerCode(router http.Handler, cookie *http.Cookie, code, serverID, subjectID string) *httptest.ResponseRecorder {
	return do(router, "POST", "/api/players/me/link-device",
		fmt.Sprintf(`{"code":%q,"serverId":%q,"subjectId":%q}`, code, serverID, subjectID), "", cookie)
}

func wantJSON(t *testing.T, what string, rec *httptest.ResponseRecorder, want map[string]string) {
	t.Helper()
	var got map[string]string
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil || rec.Code != http.StatusOK || fmt.Sprint(got) != fmt.Sprint(want) {
		t.Errorf("%s: got %d %s, want %v", what, rec.Code, rec.Body.String(), want)
	}
}

func TestServerLinkRoundTrip(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	cookie := seedSession(t, sessions, "player-1")
	secret := seedServer(t, queries, "s1")
	subject := "/api/server/players/" + steve

	wantStatus(t, "lookup before linking", asServer(router, "GET", subject, "", secret, ""), http.StatusNotFound)
	code := startServerLink(t, router, secret, steve, "Steve")
	wantStatus(t, "poll before approval", pollServer(router, secret, code), http.StatusAccepted)

	wantJSON(t, "preview", do(router, "POST", "/api/players/me/link-device/preview", `{"code":"`+code+`"}`, "", cookie), map[string]string{
		"kind": "server", "gameId": "minecraft", "serverId": "s1", "serverName": "Server s1", "subjectId": steve, "subjectName": "Steve",
	})
	wantStatus(t, "preview approves nothing", pollServer(router, secret, code), http.StatusAccepted)

	wantStatus(t, "confirm", confirmServerCode(router, cookie, code, "s1", steve), http.StatusOK)
	wantStatus(t, "confirm twice", confirmServerCode(router, cookie, code, "s1", steve), http.StatusBadRequest)
	wantJSON(t, "poll", pollServer(router, secret, code), map[string]string{"playerId": "player-1"})
	wantStatus(t, "poll twice", pollServer(router, secret, code), http.StatusGone)

	wantStatus(t, "act for the player", asServer(router, "GET", "/api/players/me/items", "", secret, "player-1"), http.StatusOK)
	wantJSON(t, "lookup", asServer(router, "GET", subject, "", secret, ""), map[string]string{"playerId": "player-1", "username": "player-1"})

	wantStatus(t, "unlink", asServer(router, "POST", subject+"/unlink", "", secret, ""), http.StatusOK)
	wantStatus(t, "unlink again", asServer(router, "POST", subject+"/unlink", "", secret, ""), http.StatusOK)
	wantStatus(t, "act after unlink", asServer(router, "GET", "/api/players/me/items", "", secret, "player-1"), http.StatusForbidden)
	wantStatus(t, "lookup after unlink", asServer(router, "GET", subject, "", secret, ""), http.StatusNotFound)
}

func TestServerLinkConfirmNeedsWhatThePreviewShowed(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	cookie := seedSession(t, sessions, "player-1")
	secret := seedServer(t, queries, "s1")
	seedServer(t, queries, "s2")
	code := startServerLink(t, router, secret, steve, "Steve")

	for name, rec := range map[string]*httptest.ResponseRecorder{
		"code alone":    do(router, "POST", "/api/players/me/link-device", `{"code":"`+code+`"}`, "", cookie),
		"no subject":    confirmServerCode(router, cookie, code, "s1", ""),
		"no server":     confirmServerCode(router, cookie, code, "", steve),
		"other server":  confirmServerCode(router, cookie, code, "s2", steve),
		"other subject": confirmServerCode(router, cookie, code, "s1", "someone-else"),
	} {
		wantStatus(t, name, rec, http.StatusBadRequest)
	}
	wantStatus(t, "poll", pollServer(router, secret, code), http.StatusAccepted)
}

func TestServerLinkCodesStayWithTheirServer(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	cookie := seedSession(t, sessions, "player-1")
	secret := seedServer(t, queries, "s1")
	other := seedServer(t, queries, "s2")
	code := startServerLink(t, router, secret, steve, "Steve")

	check := func(when string) {
		t.Helper()
		wantStatus(t, "another server polls "+when, pollServer(router, other, code), http.StatusNotFound)
		wantStatus(t, "a client polls "+when, do(router, "POST", "/api/adapter/link/poll", `{"code":"`+code+`"}`, "", nil), http.StatusNotFound)
	}
	check("before approval")
	wantStatus(t, "confirm", confirmServerCode(router, cookie, code, "s1", steve), http.StatusOK)
	check("after approval")
	wantStatus(t, "another server looks the player up", asServer(router, "GET", "/api/server/players/"+steve, "", other, ""), http.StatusNotFound)
	wantStatus(t, "another server unlinks", asServer(router, "POST", "/api/server/players/"+steve+"/unlink", "", other, ""), http.StatusOK)
	wantJSON(t, "its own server polls", pollServer(router, secret, code), map[string]string{"playerId": "player-1"})
	wantStatus(t, "still linked", asServer(router, "GET", "/api/players/me/items", "", secret, "player-1"), http.StatusOK)
}

func TestServerLinkCodesExpire(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	cookie := seedSession(t, sessions, "player-1")
	secret := seedServer(t, queries, "s1")
	unapproved := startServerLink(t, router, secret, steve, "Steve")
	approved := startServerLink(t, router, secret, steve, "Steve")
	wantStatus(t, "confirm", confirmServerCode(router, cookie, approved, "s1", steve), http.StatusOK)
	if _, err := sqlDB.Exec(`UPDATE server_link_codes SET expires_at = ?`, time.Now().UTC().Add(-time.Minute)); err != nil {
		t.Fatalf("ageing codes: %v", err)
	}

	wantStatus(t, "poll unapproved", pollServer(router, secret, unapproved), http.StatusGone)
	wantStatus(t, "poll approved", pollServer(router, secret, approved), http.StatusGone)
	wantStatus(t, "preview", do(router, "POST", "/api/players/me/link-device/preview", `{"code":"`+unapproved+`"}`, "", cookie), http.StatusBadRequest)
	wantStatus(t, "confirm late", confirmServerCode(router, cookie, unapproved, "s1", steve), http.StatusBadRequest)
}

func TestServerLinkApprovingAgainReplaces(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	seedPlayer(t, queries, "player-2")
	first, second := seedSession(t, sessions, "player-1"), seedSession(t, sessions, "player-2")
	secret := seedServer(t, queries, "s1")
	const items = "/api/players/me/items"

	// The same game account moves to another vault player.
	code := startServerLink(t, router, secret, steve, "Steve")
	wantStatus(t, "first approval", confirmServerCode(router, first, code, "s1", steve), http.StatusOK)
	again := startServerLink(t, router, secret, steve, "Steve")
	wantStatus(t, "second approval", confirmServerCode(router, second, again, "s1", steve), http.StatusOK)
	wantStatus(t, "old player", asServer(router, "GET", items, "", secret, "player-1"), http.StatusForbidden)
	wantStatus(t, "new player", asServer(router, "GET", items, "", secret, "player-2"), http.StatusOK)
	wantStatus(t, "code of the replaced approval", pollServer(router, secret, code), http.StatusGone)

	// The same vault player moves to another game account.
	alex := startServerLink(t, router, secret, "alex", "Alex")
	wantStatus(t, "third approval", confirmServerCode(router, second, alex, "s1", "alex"), http.StatusOK)
	wantStatus(t, "old game account", asServer(router, "GET", "/api/server/players/"+steve, "", secret, ""), http.StatusNotFound)
	wantStatus(t, "new game account", asServer(router, "GET", "/api/server/players/alex", "", secret, ""), http.StatusOK)
}

func TestServerLinkOfARevokedServer(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	cookie := seedSession(t, sessions, "player-1")
	secret := seedServer(t, queries, "s1")
	code := startServerLink(t, router, secret, steve, "Steve")
	if _, err := sqlDB.Exec(`UPDATE game_servers SET revoked_at = CURRENT_TIMESTAMP`); err != nil {
		t.Fatalf("revoking: %v", err)
	}

	wantStatus(t, "preview", do(router, "POST", "/api/players/me/link-device/preview", `{"code":"`+code+`"}`, "", cookie), http.StatusBadRequest)
	wantStatus(t, "confirm", confirmServerCode(router, cookie, code, "s1", steve), http.StatusBadRequest)
	wantStatus(t, "poll", pollServer(router, secret, code), http.StatusUnauthorized)
	var grants int
	if err := sqlDB.QueryRow(`SELECT COUNT(*) FROM server_grants`).Scan(&grants); err != nil || grants != 0 {
		t.Errorf("%d approvals (%v) of a revoked server", grants, err)
	}
}

func TestServerLinkStartIsRateLimitedPerGameAccount(t *testing.T) {
	router, _, queries, _ := newTestRouter(t)
	secret := seedServer(t, queries, "s1")
	other := seedServer(t, queries, "s2")
	for range startLinkRateBurst {
		startServerLink(t, router, secret, steve, "Steve")
	}
	body := `{"subjectId":"` + steve + `","subjectName":"Steve"}`
	wantStatus(t, "sixth start", asServer(router, "POST", "/api/server/link/start", body, secret, ""), http.StatusTooManyRequests)
	startServerLink(t, router, secret, "alex", "Alex")
	startServerLink(t, router, other, steve, "Steve")
}

func TestServerLinkStartRefusesUnusableAccounts(t *testing.T) {
	router, _, queries, _ := newTestRouter(t)
	secret := seedServer(t, queries, "s1")
	for _, body := range []string{
		``,
		`{"subjectId":"","subjectName":"Steve"}`,
		`{"subjectId":"a/b","subjectName":"Steve"}`,
		`{"subjectId":"a","subjectName":""}`,
		`{"subjectId":"a","subjectName":"Ste\u202eve"}`,
	} {
		wantStatus(t, body, asServer(router, "POST", "/api/server/link/start", body, secret, ""), http.StatusBadRequest)
	}
}

func TestServerLinkRoutesNeedAServer(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	cookie := seedSession(t, sessions, "player-1")
	token, _ := seedToken(t, queries, "player-1")
	for _, c := range []struct{ method, path string }{
		{"POST", "/api/server/link/start"}, {"POST", "/api/server/link/poll"},
		{"GET", "/api/server/players/" + steve}, {"POST", "/api/server/players/" + steve + "/unlink"},
	} {
		body := `{"code":"x","subjectId":"a","subjectName":"Steve"}`
		wantStatus(t, "nobody "+c.path, do(router, c.method, c.path, body, "", nil), http.StatusUnauthorized)
		wantStatus(t, "dashboard "+c.path, do(router, c.method, c.path, body, "", cookie), http.StatusUnauthorized)
		wantStatus(t, "client "+c.path, do(router, c.method, c.path, body, token, nil), http.StatusUnauthorized)
	}
}

func TestServerLinkPreviewOfAClientCode(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	cookie := seedSession(t, sessions, "player-1")
	var started struct {
		Code string `json:"code"`
	}
	if err := json.Unmarshal(do(router, "POST", "/api/adapter/link/start", "", "", nil).Body.Bytes(), &started); err != nil {
		t.Fatalf("start: %v", err)
	}
	body := `{"code":"` + started.Code + `"}`

	const preview = "/api/players/me/link-device/preview"
	wantJSON(t, "preview", do(router, "POST", preview, body, "", cookie), map[string]string{"kind": "client", "gameId": "minecraft"})
	wantStatus(t, "confirm", do(router, "POST", "/api/players/me/link-device", body, "", cookie), http.StatusOK)
	wantStatus(t, "preview once used", do(router, "POST", preview, body, "", cookie), http.StatusBadRequest)
	wantStatus(t, "unknown code", do(router, "POST", preview, `{"code":"nope"}`, "", cookie), http.StatusBadRequest)
}

func TestServerLinksAreListedAndRemoved(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	seedPlayer(t, queries, "player-2")
	cookie := seedSession(t, sessions, "player-1")
	secret := seedServer(t, queries, "s1")
	seedServer(t, queries, "s2")
	seedGrant(t, sqlDB, "s1", "player-1")
	seedGrant(t, sqlDB, "s2", "player-1")
	seedGrant(t, sqlDB, "s1", "player-2")
	const links = "/api/players/me/links"

	list := func() []map[string]any {
		t.Helper()
		rec := do(router, "GET", links, "", "", cookie)
		var got []map[string]any
		if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil || rec.Code != http.StatusOK || got == nil {
			t.Fatalf("links: %d %s", rec.Code, rec.Body.String())
		}
		return got
	}
	got := list()
	if len(got) != 2 {
		t.Fatalf("expected 2 links, got %v", got)
	}
	if l := got[0]; l["serverId"] != "s1" || l["serverName"] != "Server s1" || l["gameId"] != "minecraft" ||
		l["subjectId"] != "uuid-player-1" || l["subjectName"] != "mc-player-1" {
		t.Errorf("first link = %v", l)
	}

	wantStatus(t, "remove", do(router, "DELETE", links+"/s1", "", "", cookie), http.StatusOK)
	wantStatus(t, "remove twice", do(router, "DELETE", links+"/s1", "", "", cookie), http.StatusNotFound)
	wantStatus(t, "removed", asServer(router, "GET", "/api/players/me", "", secret, "player-1"), http.StatusForbidden)
	wantStatus(t, "another player's link", asServer(router, "GET", "/api/players/me", "", secret, "player-2"), http.StatusOK)

	rec := do(router, "POST", "/api/players/me/adapter-tokens/revoke", "", "", cookie)
	if want := `{"revoked":1}` + "\n"; rec.Code != http.StatusOK || rec.Body.String() != want {
		t.Errorf("unlink all: got %d %s, want %s", rec.Code, rec.Body.String(), want)
	}
	if got := list(); len(got) != 0 {
		t.Errorf("links after unlinking all: %v", got)
	}
	wantStatus(t, "another player after unlink all", asServer(router, "GET", "/api/players/me", "", secret, "player-2"), http.StatusOK)
}

// An approval that no server has collected must not come back after unlinking.
func TestServerLinkPollAfterUnlinkingAll(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	cookie := seedSession(t, sessions, "player-1")
	secret := seedServer(t, queries, "s1")
	code := startServerLink(t, router, secret, steve, "Steve")
	wantStatus(t, "confirm", confirmServerCode(router, cookie, code, "s1", steve), http.StatusOK)
	wantStatus(t, "unlink all", do(router, "POST", "/api/players/me/adapter-tokens/revoke", "", "", cookie), http.StatusOK)
	wantStatus(t, "poll", pollServer(router, secret, code), http.StatusGone)
}

func TestServerLinkWritesRefuseOtherSites(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	cookie := seedSession(t, sessions, "player-1")
	secret := seedServer(t, queries, "s1")
	seedGrant(t, sqlDB, "s1", "player-1")
	for _, c := range []struct{ method, path string }{
		{"POST", "/api/players/me/link-device"},
		{"POST", "/api/players/me/link-device/preview"},
		{"DELETE", "/api/players/me/links/s1"},
	} {
		req := httptest.NewRequest(c.method, c.path, nil)
		req.AddCookie(cookie)
		req.Header.Set("Sec-Fetch-Site", "cross-site")
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, req)
		wantStatus(t, c.path, rec, http.StatusForbidden)
	}
	wantStatus(t, "still linked", asServer(router, "GET", "/api/players/me", "", secret, "player-1"), http.StatusOK)
}
