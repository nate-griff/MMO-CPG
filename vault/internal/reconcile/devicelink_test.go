package reconcile

import (
	"context"
	"testing"
	"time"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

func assertDeviceLinkStatus(t *testing.T, q *db.Queries, code, want string) {
	t.Helper()
	link, err := q.GetDeviceLinkByCode(t.Context(), code)
	if err != nil {
		t.Fatalf("GetDeviceLinkByCode(%q): %v", code, err)
	}
	if link.Status != want {
		t.Errorf("device link %s: expected status %q, got %q", code, want, link.Status)
	}
}

// TestExpireStaleDeviceLinksFlipsPendingPastExpiry is the core reaper test
// (issue #72 item 3b): a code nobody ever confirmed, seeded well past its
// expires_at, gets flipped to 'Expired' -- driven directly, the way
// abandon_test.go drives SweepAbandonedSessions, rather than by waiting on a
// real ticker.
func TestExpireStaleDeviceLinksFlipsPendingPastExpiry(t *testing.T) {
	q, _ := newTestQueries(t)
	if _, err := q.CreateDeviceLink(t.Context(), db.CreateDeviceLinkParams{
		Code:      "pending-expired",
		ExpiresAt: time.Now().UTC().Add(-20 * time.Minute),
		GameID:    "minecraft",
	}); err != nil {
		t.Fatalf("CreateDeviceLink: %v", err)
	}

	count, err := ExpireStaleDeviceLinks(t.Context(), q)
	if err != nil {
		t.Fatalf("ExpireStaleDeviceLinks: %v", err)
	}
	if count != 1 {
		t.Fatalf("expected 1 device link expired, got %d", count)
	}
	assertDeviceLinkStatus(t, q, "pending-expired", "Expired")
}

// TestExpireStaleDeviceLinksFlipsConfirmedPastExpiry covers the other status
// the reaper must catch: a code the player confirmed on the dashboard but
// whose mod never actually claimed via Poll before the window elapsed (see
// adapterlink.go's Poll handler doc comment on the Confirmed branch for why
// that's a real, if unusual, path).
func TestExpireStaleDeviceLinksFlipsConfirmedPastExpiry(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	player, err := q.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	if _, err := sqlDB.Exec(
		`INSERT INTO device_links (code, player_id, status, expires_at) VALUES (?, ?, 'Confirmed', ?)`,
		"confirmed-expired", player.ID, time.Now().UTC().Add(-20*time.Minute),
	); err != nil {
		t.Fatalf("seeding expired-confirmed link: %v", err)
	}

	count, err := ExpireStaleDeviceLinks(t.Context(), q)
	if err != nil {
		t.Fatalf("ExpireStaleDeviceLinks: %v", err)
	}
	if count != 1 {
		t.Fatalf("expected 1 device link expired, got %d", count)
	}
	assertDeviceLinkStatus(t, q, "confirmed-expired", "Expired")
}

// TestExpireStaleDeviceLinksIgnoresUnexpiredRow guards against an
// over-broad WHERE clause: a code well within its 10-minute TTL must be
// left alone.
func TestExpireStaleDeviceLinksIgnoresUnexpiredRow(t *testing.T) {
	q, _ := newTestQueries(t)
	if _, err := q.CreateDeviceLink(t.Context(), db.CreateDeviceLinkParams{
		Code:      "still-valid",
		ExpiresAt: time.Now().UTC().Add(10 * time.Minute),
		GameID:    "minecraft",
	}); err != nil {
		t.Fatalf("CreateDeviceLink: %v", err)
	}

	count, err := ExpireStaleDeviceLinks(t.Context(), q)
	if err != nil {
		t.Fatalf("ExpireStaleDeviceLinks: %v", err)
	}
	if count != 0 {
		t.Fatalf("expected 0 device links expired, got %d", count)
	}
	assertDeviceLinkStatus(t, q, "still-valid", "Pending")
}

// TestExpireStaleDeviceLinksIgnoresAlreadyClaimedRow guards the other edge
// of the WHERE clause: a code that was successfully claimed (the normal,
// happy-path end of the flow) must never be dragged back to 'Expired' just
// because its expires_at has since passed -- Claimed is a terminal, correct
// state on its own, not a staleness signal.
func TestExpireStaleDeviceLinksIgnoresAlreadyClaimedRow(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	player, err := q.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	if _, err := sqlDB.Exec(
		`INSERT INTO device_links (code, player_id, status, expires_at) VALUES (?, ?, 'Claimed', ?)`,
		"claimed-old", player.ID, time.Now().UTC().Add(-20*time.Minute),
	); err != nil {
		t.Fatalf("seeding claimed link: %v", err)
	}

	count, err := ExpireStaleDeviceLinks(t.Context(), q)
	if err != nil {
		t.Fatalf("ExpireStaleDeviceLinks: %v", err)
	}
	if count != 0 {
		t.Fatalf("expected 0 device links expired (Claimed is terminal), got %d", count)
	}
	assertDeviceLinkStatus(t, q, "claimed-old", "Claimed")
}

// TestStartDeviceLinkSweeperRunsOnIntervalAndStopsOnCancel mirrors
// TestStartAbandonSweeperRunsOnIntervalAndStopsOnCancel in abandon_test.go:
// exercises the sweeper as main.go actually runs it (a real background
// goroutine on a fast ticker) and pins the shutdown contract -- the loop
// must return once its context is cancelled.
func TestStartDeviceLinkSweeperRunsOnIntervalAndStopsOnCancel(t *testing.T) {
	q, _ := newTestQueries(t)
	if _, err := q.CreateDeviceLink(t.Context(), db.CreateDeviceLinkParams{
		Code:      "ticker-expired",
		ExpiresAt: time.Now().UTC().Add(-20 * time.Minute),
		GameID:    "minecraft",
	}); err != nil {
		t.Fatalf("CreateDeviceLink: %v", err)
	}

	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	stopped := make(chan struct{})
	go func() {
		defer close(stopped)
		StartDeviceLinkSweeper(ctx, q, 10*time.Millisecond)
	}()

	deadline := time.Now().Add(10 * time.Second)
	for {
		link, err := q.GetDeviceLinkByCode(ctx, "ticker-expired")
		if err != nil {
			t.Fatalf("GetDeviceLinkByCode: %v", err)
		}
		if link.Status == "Expired" {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("sweeper never expired the stale device link (status %q)", link.Status)
		}
		time.Sleep(10 * time.Millisecond)
	}

	cancel()
	select {
	case <-stopped:
	case <-time.After(10 * time.Second):
		t.Fatal("sweeper did not return after its context was cancelled")
	}
}

// The codes game servers show live in a table of their own, and the same sweep
// covers them.
func TestExpireStaleDeviceLinksCoversServerCodes(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	if _, err := q.CreateGameServer(t.Context(), db.CreateGameServerParams{
		ID: "s1", Name: "Survival", GameID: "minecraft", SecretHash: "hash",
	}); err != nil {
		t.Fatalf("CreateGameServer: %v", err)
	}
	now := time.Now().UTC()
	want := map[string]string{"pending": "Expired", "confirmed": "Expired", "claimed": "Claimed", "live": "Pending"}
	for _, code := range []struct {
		name, status string
		expiresAt    time.Time
	}{
		{"pending", "Pending", now.Add(-20 * time.Minute)},
		{"confirmed", "Confirmed", now.Add(-20 * time.Minute)},
		{"claimed", "Claimed", now.Add(-20 * time.Minute)},
		{"live", "Pending", now.Add(10 * time.Minute)},
	} {
		if _, err := sqlDB.Exec(
			`INSERT INTO server_link_codes (code, server_id, subject_id, subject_name, status, expires_at) VALUES (?, 's1', 'u', 'Steve', ?, ?)`,
			code.name, code.status, code.expiresAt,
		); err != nil {
			t.Fatalf("seeding code: %v", err)
		}
	}

	count, err := ExpireStaleDeviceLinks(t.Context(), q)
	if err != nil || count != 2 {
		t.Fatalf("expected 2 codes expired, got %d, %v", count, err)
	}
	for code, status := range want {
		link, err := q.GetServerLinkCode(t.Context(), db.GetServerLinkCodeParams{Code: code, ServerID: "s1"})
		if err != nil || link.Status != status {
			t.Errorf("%s: status %q, %v; want %q", code, link.Status, err, status)
		}
	}
}
