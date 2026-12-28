package api

import (
	"net/http"
	"strings"
	"testing"
	"time"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/reconcile"
)

// newAbandonedFixture is one player whose session holds item-1 and item-2 (10
// coal each). Unless claimID is empty the session is claimed with it, and then
// the real sweep finds it silent for 10 minutes.
func newAbandonedFixture(t *testing.T, claimID string) claimFixture {
	t.Helper()
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	for _, id := range []string{"item-1", "item-2"} {
		if _, err := sqlDB.Exec(insertStoredCoalStack, id, player.ID, 10); err != nil {
			t.Fatalf("seeding item: %v", err)
		}
	}
	cookie := seedSession(t, sessions, player.ID)
	f := claimFixture{router, cookie, queries, createSessionForItems(t, router, cookie, "item-1", "item-2"), sqlDB}
	if claimID != "" {
		f.mustClaim(t, claimID)
	}
	if _, err := sqlDB.Exec(`UPDATE checkout_sessions SET last_heartbeat_at = datetime('now', '-10 minutes') WHERE id = ?`, f.sessionID); err != nil {
		t.Fatalf("backdating heartbeat: %v", err)
	}
	swept, err := reconcile.SweepAbandonedSessions(t.Context(), sqlDB, queries, time.Now().Add(-time.Hour), 5*time.Minute, time.Hour)
	if err != nil || swept != 1 {
		t.Fatalf("sweep: swept=%d err=%v", swept, err)
	}
	f.wantItem(t, "item-1", "Locked", 10)
	f.wantItem(t, "item-2", "Locked", 10)
	return f
}

func (f claimFixture) wantItem(t *testing.T, itemID, state string, quantity int64) {
	t.Helper()
	if item := getItem(t, f.queries, itemID); item.VaultState != state || item.Quantity != quantity {
		t.Errorf("%s: state=%s qty=%d, want %s %d", itemID, item.VaultState, item.Quantity, state, quantity)
	}
}

func (f claimFixture) resolve(t *testing.T, itemID, state string) {
	t.Helper()
	if _, err := f.queries.ResolveLockedItem(t.Context(), db.ResolveLockedItemParams{ID: itemID, VaultState: state}); err != nil {
		t.Fatalf("ResolveLockedItem: %v", err)
	}
}

func (f claimFixture) wantAbandonedConflict(t *testing.T, body any) {
	t.Helper()
	rec := f.post(t, "reconcile", body)
	if rec.Code != http.StatusConflict || !strings.Contains(rec.Body.String(), `"error":"session was abandoned`) {
		t.Errorf("expected the abandoned 409, got %d: %s", rec.Code, rec.Body.String())
	}
}

func TestLateReportFromTheClaimingClientSettlesLockedItems(t *testing.T) {
	f := newAbandonedFixture(t, "client-a")

	rec := f.post(t, "reconcile", map[string]any{
		"claimId": "client-a", "items": []map[string]any{{"itemId": "item-1", "quantity": 0}},
	})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	f.wantItem(t, "item-1", "Consumed", 0)
	f.wantItem(t, "item-2", "Stored", 10)
	session := getCheckoutSession(t, f.queries, f.sessionID)
	if session.Status != "Reconciled" || !session.EndedAt.Valid {
		t.Errorf("session status=%s ended_at=%+v, want Reconciled with an end time", session.Status, session.EndedAt)
	}

	// A repeat, whatever it says, is answered but changes nothing.
	if rec := f.post(t, "reconcile", map[string]any{"claimId": "client-a", "items": []any{}}); rec.Code != http.StatusOK {
		t.Errorf("repeat: expected 200, got %d", rec.Code)
	}
	f.wantItem(t, "item-1", "Consumed", 0)
	f.wantItem(t, "item-2", "Stored", 10)
}

func TestLateReportLeavesUnconfirmedItemsLocked(t *testing.T) {
	f := newAbandonedFixture(t, "client-a")

	rec := f.post(t, "reconcile", map[string]any{"claimId": "client-a", "items": []map[string]any{
		{"itemId": "item-1", "unconfirmed": true, "quantity": 0}, {"itemId": "item-2", "quantity": 0},
	}})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	f.wantItem(t, "item-1", "Locked", 10)
	f.wantItem(t, "item-2", "Consumed", 0)

	if rec := f.post(t, "reconcile", map[string]any{"claimId": "client-a", "items": []any{}}); rec.Code != http.StatusOK {
		t.Errorf("repeat: expected 200, got %d", rec.Code)
	}
	f.wantItem(t, "item-1", "Locked", 10)
}

func TestLateReportNeedsTheRecordedClaim(t *testing.T) {
	report := []map[string]any{{"itemId": "item-1", "quantity": 0}}
	for name, tc := range map[string]struct {
		claimedAs string
		body      map[string]any
	}{
		"other claim":       {"client-a", map[string]any{"claimId": "client-b", "items": report}},
		"no claim sent":     {"client-a", map[string]any{"items": report}},
		"never claimed":     {"", map[string]any{"claimId": "client-a", "items": report}},
		"never, none sent":  {"", map[string]any{"items": report}},
		"other claim, none": {"client-a", map[string]any{"claimId": "client-b", "items": []any{}}},
	} {
		t.Run(name, func(t *testing.T) {
			f := newAbandonedFixture(t, tc.claimedAs)
			f.wantAbandonedConflict(t, tc.body)
			f.wantItem(t, "item-1", "Locked", 10)
			f.wantItem(t, "item-2", "Locked", 10)
			if status := getCheckoutSession(t, f.queries, f.sessionID).Status; status != "Abandoned" {
				t.Errorf("session status = %s, want Abandoned", status)
			}
		})
	}
}

func TestLateReportNeverChangesAnItemAnAdministratorSettled(t *testing.T) {
	report := map[string]any{"claimId": "client-a", "items": []map[string]any{
		{"itemId": "item-1", "quantity": 0}, {"itemId": "item-2", "quantity": 0},
	}}

	t.Run("one settled", func(t *testing.T) {
		f := newAbandonedFixture(t, "client-a")
		f.resolve(t, "item-1", "Stored")
		if rec := f.post(t, "reconcile", report); rec.Code != http.StatusOK {
			t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
		}
		f.wantItem(t, "item-1", "Stored", 10)
		f.wantItem(t, "item-2", "Consumed", 0)
	})

	t.Run("all settled", func(t *testing.T) {
		f := newAbandonedFixture(t, "client-a")
		f.resolve(t, "item-1", "Stored")
		f.resolve(t, "item-2", "Consumed")
		f.wantAbandonedConflict(t, report)
		f.wantAbandonedConflict(t, map[string]any{"claimId": "client-a", "items": []any{}})
		f.wantItem(t, "item-1", "Stored", 10)
		f.wantItem(t, "item-2", "Consumed", 10)
	})

	// Returned, sent out again and Locked again: it now belongs to a session the
	// old report knows nothing about.
	t.Run("locked for a later session", func(t *testing.T) {
		f := newAbandonedFixture(t, "client-a")
		f.resolve(t, "item-1", "Stored")
		f.resolve(t, "item-2", "Consumed")
		later := createSessionForItems(t, f.router, f.cookie, "item-1")
		if _, err := f.queries.MarkCanonicalItemLocked(t.Context(), "item-1"); err != nil {
			t.Fatalf("MarkCanonicalItemLocked: %v", err)
		}
		f.wantAbandonedConflict(t, report)
		f.wantItem(t, "item-1", "Locked", 10)
		if got := getItem(t, f.queries, "item-1").CheckedOutToSessionID.String; got != later {
			t.Errorf("item-1 belongs to session %q, want %q", got, later)
		}
	})
}

// The player may have started another checkout since, and one active session per
// game must not stop the late report.
func TestLateReportWhileAnotherSessionIsActive(t *testing.T) {
	f := newAbandonedFixture(t, "client-a")
	if _, err := f.sqlDB.Exec(insertStoredCoalStack, "item-3", "player-1", 5); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	active := createSessionForItems(t, f.router, f.cookie, "item-3")

	rec := f.post(t, "reconcile", map[string]any{"claimId": "client-a", "items": []any{}})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	f.wantItem(t, "item-1", "Stored", 10)
	f.wantItem(t, "item-3", "CheckedOut", 5)
	if status := getCheckoutSession(t, f.queries, active).Status; status != "Active" {
		t.Errorf("the other session is %s, want Active", status)
	}
}

func TestLateReportWithAnInvalidBodyChangesNothing(t *testing.T) {
	f := newAbandonedFixture(t, "client-a")
	rec := f.post(t, "reconcile", map[string]any{
		"claimId": "client-a", "items": []map[string]any{{"itemId": "item-1", "quantity": 0}, {"itemId": "not-in-session"}},
	})
	if rec.Code != http.StatusBadRequest {
		t.Errorf("expected 400, got %d: %s", rec.Code, rec.Body.String())
	}
	f.wantItem(t, "item-1", "Locked", 10)
	f.wantItem(t, "item-2", "Locked", 10)
}
