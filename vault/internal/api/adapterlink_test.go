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

func TestLinkPollReturnsPendingBeforeConfirm(t *testing.T) {
	router, _, _, _ := newTestRouter(t)
	startRec := httptest.NewRecorder()
	router.ServeHTTP(startRec, httptest.NewRequest(http.MethodPost, "/api/adapter/link/start", nil))
	var started struct {
		Code string `json:"code"`
	}
	json.Unmarshal(startRec.Body.Bytes(), &started)

	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/api/adapter/link/poll?code="+started.Code, nil))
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
	router.ServeHTTP(pollRec, httptest.NewRequest(http.MethodGet, "/api/adapter/link/poll?code="+started.Code, nil))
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
	router.ServeHTTP(secondPollRec, httptest.NewRequest(http.MethodGet, "/api/adapter/link/poll?code="+started.Code, nil))
	if secondPollRec.Code != http.StatusGone {
		t.Fatalf("second poll after claim: expected 410, got %d", secondPollRec.Code)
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
	})
	if err != nil {
		t.Fatalf("CreateDeviceLink: %v", err)
	}

	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/api/adapter/link/poll?code="+link.Code, nil))
	if rec.Code != http.StatusGone {
		t.Fatalf("expected 410 for expired unconfirmed code, got %d: %s", rec.Code, rec.Body.String())
	}
}
