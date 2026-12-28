package reconcile

import (
	"context"
	"log"
	"time"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// ExpireStaleDeviceLinks flips any device_links row still 'Pending' or
// 'Confirmed' whose expires_at has passed to 'Expired' (issue #72 item 3b).
// It returns the number of rows actually flipped. It does the same for the
// codes game servers show, in server_link_codes.
//
// Unlike SweepAbandonedSessions in abandon.go, this needs no *sql.DB and no
// explicit transaction: the underlying query is a single UPDATE whose WHERE
// clause re-checks each row's real status and expires_at at the instant it
// runs (see ExpireStaleDeviceLinks' doc comment in db/queries.sql), so it is
// already an atomic compare-and-swap over every matching row at once. There
// is no multi-statement side effect to coordinate the way abandoning a
// session also has to lock that session's items, so a second table's write
// never needs to land inside the same transaction as this one.
func ExpireStaleDeviceLinks(ctx context.Context, q *db.Queries) (int64, error) {
	now := time.Now().UTC()
	devices, err := q.ExpireStaleDeviceLinks(ctx, now)
	if err != nil {
		return 0, err
	}
	servers, err := q.ExpireStaleServerLinkCodes(ctx, now)
	return devices + servers, err
}

// StartDeviceLinkSweeper runs ExpireStaleDeviceLinks on a fixed interval
// until ctx is cancelled. Mirrors StartAbandonSweeper's shape exactly (same
// ticker-based loop, same shutdown-on-ctx-cancel contract) -- intended to be
// launched with `go StartDeviceLinkSweeper(...)` from main.go, alongside the
// existing `go reconcile.StartAbandonSweeper(...)` call, sharing that same
// sweepCtx so both background loops stop together on graceful shutdown.
func StartDeviceLinkSweeper(ctx context.Context, q *db.Queries, interval time.Duration) {
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			// Mirrors SweepAbandonedSessions' logging contract: the count
			// and the error are both reported when present, never one
			// instead of the other.
			count, err := ExpireStaleDeviceLinks(ctx, q)
			if count > 0 {
				log.Printf("device link sweep: expired %d stale link code(s)", count)
			}
			if err != nil {
				log.Printf("device link sweep failed: %v", err)
			}
		}
	}
}
