package api

import (
	"database/sql"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// claimFixture is one player with one real checkout holding item-1 (10 coal).
type claimFixture struct {
	router    http.Handler
	cookie    *http.Cookie
	queries   *db.Queries
	sessionID string
	sqlDB     *sql.DB
}

func newClaimFixture(t *testing.T) claimFixture {
	t.Helper()
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 10); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	return claimFixture{router, cookie, queries, createSessionForItems(t, router, cookie, "item-1"), sqlDB}
}

func (f claimFixture) post(t *testing.T, action string, body any) *httptest.ResponseRecorder {
	t.Helper()
	return postSessionJSON(t, f.router, f.cookie, "/api/sessions/"+f.sessionID+"/"+action, body)
}

func (f claimFixture) mustClaim(t *testing.T, claimID string) {
	t.Helper()
	if rec := f.post(t, "claim", map[string]any{"claimId": claimID}); rec.Code != http.StatusOK {
		t.Fatalf("claiming as %q: expected 200, got %d: %s", claimID, rec.Code, rec.Body.String())
	}
}

func TestClaimIsExclusiveAndRepeatable(t *testing.T) {
	f := newClaimFixture(t)
	f.mustClaim(t, "client-a")

	session := getCheckoutSession(t, f.queries, f.sessionID)
	if session.ClaimID.String != "client-a" {
		t.Errorf("claim_id = %+v, want client-a", session.ClaimID)
	}
	if !session.LastHeartbeatAt.Valid {
		t.Error("expected a claim to set last_heartbeat_at, so the sweep never returns a claimed session's items to Stored")
	}

	rec := f.post(t, "claim", map[string]any{"claimId": "client-b"})
	if rec.Code != http.StatusConflict {
		t.Fatalf("second client: expected 409, got %d: %s", rec.Code, rec.Body.String())
	}
	if got := getCheckoutSession(t, f.queries, f.sessionID).ClaimID.String; got != "client-a" {
		t.Errorf("claim_id after a refused claim = %q, want client-a", got)
	}
	f.mustClaim(t, "client-a")
}

// The mod gives nothing without this body: a vault that has no claim route
// answers 200 with its web page.
func TestClaimConfirmsInJSON(t *testing.T) {
	f := newClaimFixture(t)
	rec := f.post(t, "claim", map[string]any{"claimId": "client-a"})
	if got := strings.TrimSpace(rec.Body.String()); got != `{"claimed":true}` {
		t.Errorf("body = %q", got)
	}
}

func TestUnknownAPIPathsAre404NotTheWebPage(t *testing.T) {
	page := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.Write([]byte("page")) })
	for path, want := range map[string]int{
		"/api":                 http.StatusNotFound,
		"/api/sessions/x/nope": http.StatusNotFound,
		"/":                    http.StatusOK,
		"/apiary":              http.StatusOK,
	} {
		rec := httptest.NewRecorder()
		spaFallback(page)(rec, httptest.NewRequest(http.MethodGet, path, nil))
		if rec.Code != want {
			t.Errorf("%s: got %d, want %d", path, rec.Code, want)
		}
	}
}

func TestClaimRejectsBadBody(t *testing.T) {
	f := newClaimFixture(t)
	for name, body := range map[string]any{
		"missing":    map[string]any{},
		"empty":      map[string]any{"claimId": ""},
		"not string": map[string]any{"claimId": 7},
		"too long":   map[string]any{"claimId": strings.Repeat("x", 65)},
	} {
		if rec := f.post(t, "claim", body); rec.Code != http.StatusBadRequest {
			t.Errorf("%s: expected 400, got %d", name, rec.Code)
		}
	}
	if getCheckoutSession(t, f.queries, f.sessionID).ClaimID.Valid {
		t.Error("a rejected body claimed the session")
	}
	f.mustClaim(t, strings.Repeat("x", 64))
}

func TestClaimReturns404WhenNotTheCallersActiveSession(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	for _, id := range []string{"player-1", "player-2"} {
		if _, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: id, DiscordID: "d-" + id, Username: id}); err != nil {
			t.Fatalf("CreatePlayer: %v", err)
		}
	}
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", "player-1", 10); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	owner, other := seedSession(t, sessions, "player-1"), seedSession(t, sessions, "player-2")
	sessionID := createSessionForItems(t, router, owner, "item-1")
	path := "/api/sessions/" + sessionID + "/claim"
	body := map[string]any{"claimId": "client-a"}

	if rec := postSessionJSON(t, router, owner, "/api/sessions/no-such-session/claim", body); rec.Code != http.StatusNotFound {
		t.Errorf("missing session: expected 404, got %d", rec.Code)
	}
	if rec := postSessionJSON(t, router, other, path, body); rec.Code != http.StatusNotFound {
		t.Errorf("another player's session: expected 404, got %d", rec.Code)
	}
	if getCheckoutSession(t, queries, sessionID).ClaimID.Valid {
		t.Error("another player's claim was recorded")
	}
	for _, status := range []string{"Reconciled", "Abandoned"} {
		if _, err := sqlDB.Exec(`UPDATE checkout_sessions SET status = ? WHERE id = ?`, status, sessionID); err != nil {
			t.Fatalf("setting status: %v", err)
		}
		if rec := postSessionJSON(t, router, owner, path, body); rec.Code != http.StatusNotFound {
			t.Errorf("%s session: expected 404, got %d", status, rec.Code)
		}
	}
}

// TestReconcileOfClaimedSessionNeedsMatchingClaimID is the duplication itself:
// client A is handing items out when client B asks to return everything.
func TestReconcileOfClaimedSessionNeedsMatchingClaimID(t *testing.T) {
	f := newClaimFixture(t)
	f.mustClaim(t, "client-a")

	for name, body := range map[string]any{
		"empty, no claimId":       map[string]any{"items": []any{}},
		"empty, other claimId":    map[string]any{"items": []any{}, "claimId": "client-b"},
		"reported, no claimId":    map[string]any{"items": []map[string]any{{"itemId": "item-1", "quantity": 3}}},
		"reported, empty claimId": map[string]any{"items": []map[string]any{{"itemId": "item-1", "quantity": 3}}, "claimId": ""},
	} {
		rec := f.post(t, "reconcile", body)
		if rec.Code != http.StatusConflict {
			t.Fatalf("%s: expected 409, got %d: %s", name, rec.Code, rec.Body.String())
		}
		if !strings.Contains(rec.Body.String(), "claimed by another game client") || !strings.HasPrefix(rec.Header().Get("Content-Type"), "text/plain") {
			t.Errorf("%s: expected the plain-text claim message, got %q (%s)", name, rec.Body.String(), rec.Header().Get("Content-Type"))
		}
		if item := getItem(t, f.queries, "item-1"); item.VaultState != "CheckedOut" || item.Quantity != 10 {
			t.Fatalf("%s: item changed to state=%s qty=%d", name, item.VaultState, item.Quantity)
		}
		if status := getCheckoutSession(t, f.queries, f.sessionID).Status; status != "Active" {
			t.Fatalf("%s: session became %s", name, status)
		}
	}

	rec := f.post(t, "reconcile", map[string]any{
		"claimId": "client-a", "items": []map[string]any{{"itemId": "item-1", "quantity": 4}},
	})
	if rec.Code != http.StatusOK {
		t.Fatalf("claiming client: expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	if item := getItem(t, f.queries, "item-1"); item.VaultState != "Stored" || item.Quantity != 4 {
		t.Errorf("after reconcile: state=%s qty=%d, want Stored 4", item.VaultState, item.Quantity)
	}
	// Already closed, so the replay answer is the same for everyone, as before.
	if rec := f.post(t, "reconcile", map[string]any{"items": []any{}}); rec.Code != http.StatusOK {
		t.Errorf("replay on a Reconciled session: expected 200, got %d", rec.Code)
	}
}

func TestReconcileOfUnclaimedSessionIgnoresClaimID(t *testing.T) {
	f := newClaimFixture(t)
	if rec := f.post(t, "reconcile", map[string]any{"items": []any{}, "claimId": "client-a"}); rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	if state := getItem(t, f.queries, "item-1").VaultState; state != "Stored" {
		t.Errorf("item state = %s, want Stored", state)
	}
}

// TestConcurrentClaimsHaveOneWinner runs on the multi-connection harness, so
// the claims really do overlap the way two game windows' requests would.
func TestConcurrentClaimsHaveOneWinner(t *testing.T) {
	router, sessions, queries, sqlDB := newMultiConnTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 10); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	sessionID := createSessionForItems(t, router, cookie, "item-1")

	const clients = 8
	codes := make([]int, clients)
	var wg sync.WaitGroup
	for i := range clients {
		wg.Go(func() {
			codes[i] = postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/claim",
				map[string]any{"claimId": fmt.Sprintf("client-%d", i)}).Code
		})
	}
	wg.Wait()

	winner := ""
	for i, code := range codes {
		switch code {
		case http.StatusOK:
			if winner != "" {
				t.Fatalf("more than one client claimed the session: %v", codes)
			}
			winner = fmt.Sprintf("client-%d", i)
		case http.StatusConflict:
		default:
			t.Errorf("client %d: unexpected status %d", i, code)
		}
	}
	if winner == "" {
		t.Fatalf("no client claimed the session: %v", codes)
	}
	if got := getCheckoutSession(t, queries, sessionID).ClaimID.String; got != winner {
		t.Errorf("claim_id = %q, want the winner %q", got, winner)
	}
}

// An adapter that sent an item into the game but never saw it arrive does not
// know whether the player has it. Returning it to Stored could duplicate it and
// Consumed could destroy it, so it is Locked for an administrator to settle.
func TestReconcileLocksAnUnconfirmedItem(t *testing.T) {
	f := newClaimFixture(t)
	f.mustClaim(t, "client-a")

	rec := f.post(t, "reconcile", map[string]any{
		"claimId": "client-a", "items": []map[string]any{{"itemId": "item-1", "unconfirmed": true}},
	})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	if item := getItem(t, f.queries, "item-1"); item.VaultState != "Locked" || item.Quantity != 10 {
		t.Errorf("after reconcile: state=%s qty=%d, want Locked 10", item.VaultState, item.Quantity)
	}
	if status := getCheckoutSession(t, f.queries, f.sessionID).Status; status != "Reconciled" {
		t.Errorf("session status = %s, want Reconciled", status)
	}
}

// A heartbeat can record that an item is used up before the final report, which
// need not mention it again. It must not come home as an empty row.
func TestReconcileConsumesAnItemAHeartbeatAlreadyUsedUp(t *testing.T) {
	for name, final := range map[string][]map[string]any{
		"not reported again":        {},
		"reported without quantity": {{"itemId": "item-1"}},
	} {
		t.Run(name, func(t *testing.T) {
			f := newClaimFixture(t)
			rec := f.post(t, "heartbeat", map[string]any{"items": []map[string]any{{"itemId": "item-1", "quantity": 0}}})
			if rec.Code != http.StatusOK {
				t.Fatalf("heartbeat: expected 200, got %d: %s", rec.Code, rec.Body.String())
			}
			if rec := f.post(t, "reconcile", map[string]any{"items": final}); rec.Code != http.StatusOK {
				t.Fatalf("reconcile: expected 200, got %d: %s", rec.Code, rec.Body.String())
			}
			if item := getItem(t, f.queries, "item-1"); item.VaultState != "Consumed" {
				t.Errorf("after reconcile: state=%s qty=%d, want Consumed", item.VaultState, item.Quantity)
			}
		})
	}
}

// Unconfirmed wins over a reported quantity: a report that says both must not
// write the item off.
func TestReconcileNeverConsumesAnUnconfirmedItem(t *testing.T) {
	f := newClaimFixture(t)

	rec := f.post(t, "reconcile", map[string]any{
		"items": []map[string]any{{"itemId": "item-1", "quantity": 0, "unconfirmed": true}},
	})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	if item := getItem(t, f.queries, "item-1"); item.VaultState != "Locked" || item.Quantity != 10 {
		t.Errorf("after reconcile: state=%s qty=%d, want Locked 10", item.VaultState, item.Quantity)
	}
}

// Once a session is claimed, only the claiming client's heartbeats change its
// items. One without a claim id, as older adapters send, still keeps it alive.
func TestHeartbeatOfClaimedSessionChangesItemsOnlyForTheClaimingClient(t *testing.T) {
	report := []map[string]any{{"itemId": "item-1", "quantity": 4, "durability": 0.5}}
	for name, tc := range map[string]struct {
		body         map[string]any
		wantCode     int
		wantQuantity int64
		wantAlive    bool
	}{
		"claiming client":     {map[string]any{"claimId": "client-a", "items": report}, http.StatusOK, 4, true},
		"other claim":         {map[string]any{"claimId": "client-b", "items": report}, http.StatusConflict, 10, false},
		"other claim, empty":  {map[string]any{"claimId": "client-b", "items": []any{}}, http.StatusConflict, 10, false},
		"no claim id":         {map[string]any{"items": report}, http.StatusOK, 10, true},
		"no claim id, empty":  {map[string]any{"items": []any{}}, http.StatusOK, 10, true},
		"no claim, bad item":  {map[string]any{"items": []map[string]any{{"itemId": "not-in-session"}}}, http.StatusBadRequest, 10, false},
		"own claim, bad item": {map[string]any{"claimId": "client-a", "items": []map[string]any{{"itemId": "not-in-session"}}}, http.StatusBadRequest, 10, false},
	} {
		t.Run(name, func(t *testing.T) {
			f := newClaimFixture(t)
			f.mustClaim(t, "client-a")
			if _, err := f.sqlDB.Exec(`UPDATE checkout_sessions SET last_heartbeat_at = datetime('now', '-4 minutes') WHERE id = ?`, f.sessionID); err != nil {
				t.Fatalf("backdating heartbeat: %v", err)
			}
			before := getCheckoutSession(t, f.queries, f.sessionID).LastHeartbeatAt.Time

			rec := f.post(t, "heartbeat", tc.body)
			if rec.Code != tc.wantCode {
				t.Fatalf("expected %d, got %d: %s", tc.wantCode, rec.Code, rec.Body.String())
			}
			item := getItem(t, f.queries, "item-1")
			if item.VaultState != "CheckedOut" || item.Quantity != tc.wantQuantity {
				t.Errorf("item: state=%s qty=%d, want CheckedOut %d", item.VaultState, item.Quantity, tc.wantQuantity)
			}
			if changed := item.StatsJson != "{}"; changed != (tc.wantQuantity != 10) {
				t.Errorf("stats_json = %s", item.StatsJson)
			}
			if alive := getCheckoutSession(t, f.queries, f.sessionID).LastHeartbeatAt.Time.After(before); alive != tc.wantAlive {
				t.Errorf("heartbeat recorded = %v, want %v", alive, tc.wantAlive)
			}
		})
	}
}

func TestHeartbeatOfUnclaimedSessionIgnoresClaimID(t *testing.T) {
	f := newClaimFixture(t)
	rec := f.post(t, "heartbeat", map[string]any{
		"claimId": "client-a", "items": []map[string]any{{"itemId": "item-1", "quantity": 4}},
	})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	if item := getItem(t, f.queries, "item-1"); item.Quantity != 4 {
		t.Errorf("quantity = %d, want 4", item.Quantity)
	}
	if getCheckoutSession(t, f.queries, f.sessionID).ClaimID.Valid {
		t.Error("a heartbeat claimed the session")
	}
}
