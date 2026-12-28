package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

func TestLinkStartReturnsPendingCode(t *testing.T) {
	router, _, _, _ := newTestRouter(t)
	req := httptest.NewRequest(http.MethodPost, "/api/adapter/link/start", nil)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got struct {
		Code      string `json:"code"`
		ExpiresAt string `json:"expiresAt"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("unmarshalling: %v", err)
	}
	if got.Code == "" || got.ExpiresAt == "" {
		t.Fatalf("expected non-empty code and expiresAt, got %+v", got)
	}
}

// pollRequest builds a POST /api/adapter/link/poll request carrying code in
// a decoded JSON body -- issue #72 item 3c moved Poll off a URL query
// parameter (where a bearer-equivalent credential would land in access
// logs, proxy logs, and browser history) onto the same POST-with-body shape
// Confirm already used, matching VaultApiClient.linkPoll on the mod side.
func pollRequest(code string) *http.Request {
	body, _ := json.Marshal(map[string]string{"code": code})
	return httptest.NewRequest(http.MethodPost, "/api/adapter/link/poll", bytes.NewReader(body))
}

func TestLinkPollReturnsPendingBeforeConfirm(t *testing.T) {
	router, _, _, _ := newTestRouter(t)
	startRec := httptest.NewRecorder()
	router.ServeHTTP(startRec, httptest.NewRequest(http.MethodPost, "/api/adapter/link/start", nil))
	var started struct {
		Code string `json:"code"`
	}
	json.Unmarshal(startRec.Body.Bytes(), &started)

	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, pollRequest(started.Code))
	if rec.Code != http.StatusAccepted {
		t.Fatalf("expected 202 pending, got %d: %s", rec.Code, rec.Body.String())
	}
}

func TestLinkConfirmThenPollReturnsTokenOnce(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	startRec := httptest.NewRecorder()
	router.ServeHTTP(startRec, httptest.NewRequest(http.MethodPost, "/api/adapter/link/start", nil))
	var started struct {
		Code string `json:"code"`
	}
	json.Unmarshal(startRec.Body.Bytes(), &started)

	confirmBody, _ := json.Marshal(map[string]string{"code": started.Code})
	confirmReq := httptest.NewRequest(http.MethodPost, "/api/players/me/link-device", bytes.NewReader(confirmBody))
	confirmReq.AddCookie(cookie)
	confirmRec := httptest.NewRecorder()
	router.ServeHTTP(confirmRec, confirmReq)
	if confirmRec.Code != http.StatusOK {
		t.Fatalf("confirm: expected 200, got %d: %s", confirmRec.Code, confirmRec.Body.String())
	}

	pollRec := httptest.NewRecorder()
	router.ServeHTTP(pollRec, pollRequest(started.Code))
	if pollRec.Code != http.StatusOK {
		t.Fatalf("first poll after confirm: expected 200 with token, got %d: %s", pollRec.Code, pollRec.Body.String())
	}
	var claimed struct {
		Token    string `json:"token"`
		PlayerID string `json:"playerId"`
	}
	json.Unmarshal(pollRec.Body.Bytes(), &claimed)
	if claimed.Token == "" || claimed.PlayerID != player.ID {
		t.Fatalf("expected token + correct playerId, got %+v", claimed)
	}

	secondPollRec := httptest.NewRecorder()
	router.ServeHTTP(secondPollRec, pollRequest(started.Code))
	if secondPollRec.Code != http.StatusGone {
		t.Fatalf("second poll after claim: expected 410, got %d", secondPollRec.Code)
	}
}

// TestLinkPollOldGetWithQueryParamShapeIsGone is the regression test for
// issue #72 item 3c's migration itself: the route that used to accept
// GET .../poll?code=... must no longer silently keep answering that shape
// (which would mean this "migration" was actually just adding a second,
// still-live way to leak the code into logs/history, not replacing the
// leaky one).
//
// The actual status this router answers with is 401, not the 404/405 a
// bare "no route registered for this method" might suggest -- confirmed to
// be a pre-existing property of this router's shape, not something item 3c
// introduced: /api/adapter/link/start (untouched by this change, still
// POST-only, still exists at the same top-level literal path) exhibits the
// identical 401-on-GET behavior. Both routes are literal top-level chi
// routes that overlap the "/api" prefix chi also mounts as a subrouter for
// the RequireAdapterTokenOrSession-guarded group; when neither route's own
// literal node has a handler for the requested method, chi falls through to
// that mount, whose auth middleware runs (and rejects) before the mount's
// own internal 404 would ever be reached. Whatever exact status a
// wrong-method request here produces, the load-bearing property this test
// exists to pin is that it is never 200/202/410 -- i.e. the old shape never
// reaches Poll's handler at all.
func TestLinkPollOldGetWithQueryParamShapeIsGone(t *testing.T) {
	router, _, queries, _ := newTestRouter(t)
	link, err := queries.CreateDeviceLink(t.Context(), db.CreateDeviceLinkParams{
		Code:      "getshape",
		ExpiresAt: time.Now().UTC().Add(10 * time.Minute),
		GameID:    "minecraft",
	})
	if err != nil {
		t.Fatalf("CreateDeviceLink: %v", err)
	}

	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/api/adapter/link/poll?code="+link.Code, nil))
	switch rec.Code {
	case http.StatusOK, http.StatusAccepted, http.StatusGone:
		t.Fatalf("the old GET-with-query-param shape must not still be answered by Poll's handler, got %d: %s", rec.Code, rec.Body.String())
	}
}

// TestLinkPollReturnsGoneForExpiredUnconfirmedCode covers a code that
// expired before the player ever confirmed it. No task in this plan writes
// status = 'Expired' (there's no reaper job), so a naive implementation
// that only switches on link.Status would poll this as "pending" forever.
// Poll must detect expiry itself from expires_at instead.
func TestLinkPollReturnsGoneForExpiredUnconfirmedCode(t *testing.T) {
	router, _, queries, _ := newTestRouter(t)
	link, err := queries.CreateDeviceLink(t.Context(), db.CreateDeviceLinkParams{
		Code:      "expired1",
		ExpiresAt: time.Now().UTC().Add(-1 * time.Minute),
		GameID:    "minecraft",
	})
	if err != nil {
		t.Fatalf("CreateDeviceLink: %v", err)
	}

	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, pollRequest(link.Code))
	if rec.Code != http.StatusGone {
		t.Fatalf("expected 410 for expired unconfirmed code, got %d: %s", rec.Code, rec.Body.String())
	}
}

// TestLinkPollReturnsGoneForExpiredConfirmedCode covers the hardening gap a
// review pass found: ConfirmDeviceLink only enforces expires_at at the
// moment of confirmation, so nothing previously stopped a Confirmed code
// from being claimed via Poll indefinitely afterward -- a code the real mod
// confirmed but never actually claimed (or one an attacker observed and sat
// on) stayed a live, unauthenticated, full-adapter-token bearer credential
// forever. Seeded directly via raw SQL rather than through Confirm, since
// ConfirmDeviceLink's own expiry check makes it impossible to reach this
// state (an already-expired code) through the real confirm flow -- this
// reproduces "confirmed while valid, then the window elapsed before Poll
// ever ran" without needing to wait out a real 10-minute TTL in a test.
func TestLinkPollReturnsGoneForExpiredConfirmedCode(t *testing.T) {
	router, _, queries, sqlDB := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	if _, err := sqlDB.Exec(
		`INSERT INTO device_links (code, player_id, status, expires_at) VALUES (?, ?, 'Confirmed', ?)`,
		"confirmed1", player.ID, time.Now().UTC().Add(-1*time.Minute),
	); err != nil {
		t.Fatalf("seeding expired-confirmed link: %v", err)
	}

	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, pollRequest("confirmed1"))
	if rec.Code != http.StatusGone {
		t.Fatalf("expected 410 for expired confirmed code, got %d: %s", rec.Code, rec.Body.String())
	}
}
