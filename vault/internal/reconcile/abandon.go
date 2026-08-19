// Package reconcile holds the vault-side background jobs that close out
// checkout sessions the game never closed itself.
package reconcile

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"time"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// SweepAbandonedSessions flips any 'Active' checkout session whose
// last_heartbeat_at (or, if it never got one, started_at) is older than
// timeout to 'Abandoned', locking its items so they're excluded from any
// new checkout until a manual reconciliation step runs - see Architecture
// section 4's crash/abandon case and the spec's stated Phase 1 scope cut (no
// admin unlock tooling yet; a Locked item is fixed via direct DB access).
// It returns the number of sessions actually flipped.
//
// It takes both the *sql.DB and the *db.Queries, rather than the *db.Queries
// alone that Task 10's brief specified, because each session's sweep has to
// run in its own transaction and db.Queries deliberately hides the DBTX it was
// built over - there is no way to reach BeginTx from it. This mirrors how
// every other multi-write path in the vault is wired (api.SessionsHandler and
// api.WalletHandler both carry Queries plus DB for exactly this reason).
//
// Concurrency, which is the whole point of this function: it runs in a
// background goroutine against the same database as the live
// Heartbeat/Reconcile handlers, so the candidate list below is only ever a
// *hint*. Between reading it and writing, the mod can legitimately reconcile a
// session or send a late heartbeat proving it is alive. Every real decision is
// therefore re-made inside sweepSession's transaction, against the same cutoff,
// as a compare-and-swap.
func SweepAbandonedSessions(ctx context.Context, sqlDB *sql.DB, q *db.Queries, timeout time.Duration) (int, error) {
	// UTC, not local time: the staleness comparison happens in SQLite, which
	// stores these timestamps as text and writes heartbeats with
	// CURRENT_TIMESTAMP - always UTC. A local cutoff on a host east of UTC
	// would look later than it is and sweep live sessions early; west of UTC
	// it would never sweep anything. (Same trap adapterlink.go documents for
	// device_links.expires_at.)
	cutoff := time.Now().UTC().Add(-timeout)
	candidates, err := q.ListStaleActiveSessions(ctx, cutoff)
	if err != nil {
		return 0, err
	}

	swept := 0
	// One bad session must not disable the sweep for every other session: this
	// job is the last line of defence for items stranded by a crashed game
	// (nothing else ever frees them), so failures are collected and the loop
	// carries on rather than returning early and leaving healthy candidates
	// unswept run after run.
	var errs []error
	for _, candidate := range candidates {
		flipped, err := sweepSession(ctx, sqlDB, q, candidate.ID, cutoff)
		if err != nil {
			errs = append(errs, fmt.Errorf("sweeping session %s: %w", candidate.ID, err))
			continue
		}
		if flipped {
			swept++
		}
	}
	return swept, errors.Join(errs...)
}

// sweepSession abandons one session and locks its items, atomically, or does
// nothing at all. It reports whether the session was flipped.
//
// Everything runs on txQueries and never on q: q issues its statements as
// separate autocommit calls against the pool, so a write made through it
// would fall outside this function's transaction and could interleave with a
// concurrent Heartbeat/Reconcile - precisely the hazard this function exists
// to avoid. (Under main.go's old SetMaxOpenConns(1) this would also have
// deadlocked the process outright, since the open transaction held the
// pool's only connection and q had nowhere else to get one from. The pool
// now holds several connections, so that particular deadlock can no longer
// happen - but the atomicity argument above is the one that actually
// matters, and it never depended on pool size: SQLite grants its write lock
// to only one transaction at a time regardless of how many *sql.DB
// connections exist, so what protects this function is that its own writes
// and its compare-and-swap read all happen inside one transaction, not how
// many physical connections the process has open.)
//
// The session compare-and-swap runs first, before the item writes, because
// it is the single decision point: a miss means some other path legitimately
// owns this session now, so nothing at all -- not even the item writes --
// should happen.
//
// It no longer needs to *also* be the transaction's first write to pin
// SQLite's write lock the way it used to: this transaction (like every
// BeginTx in this process) now runs BEGIN IMMEDIATE (issue #86,
// dsnPragmas' _txlock=immediate in cmd/vault/main.go), which acquires that
// lock at BeginTx itself, before any statement -- read or write -- runs.
// There is no reader-to-writer upgrade race to avoid here any more, because
// this transaction is never in a read-first state to upgrade from. The
// ordering above is kept anyway, and is still exactly correct, for the
// decision-point reason alone.
func sweepSession(ctx context.Context, sqlDB *sql.DB, q *db.Queries, sessionID string, cutoff time.Time) (bool, error) {
	tx, err := sqlDB.BeginTx(ctx, nil)
	if err != nil {
		return false, err
	}
	defer tx.Rollback()
	txQueries := q.WithTx(tx)

	// MarkCheckoutSessionAbandoned re-evaluates the full staleness predicate
	// against the same cutoff the candidate read used. sql.ErrNoRows means the
	// session stopped being stale-and-Active underneath us - the mod
	// reconciled it, or heartbeat to prove it is alive - so this sweep lost the
	// race and must abort cleanly, leaving the row exactly as the winner left
	// it. That is a normal outcome, not an error: the next tick re-evaluates.
	session, err := txQueries.MarkCheckoutSessionAbandoned(ctx, db.MarkCheckoutSessionAbandonedParams{
		ID: sessionID, Cutoff: cutoff,
	})
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}

	// Read the item list off the row the compare-and-swap returned, not off
	// the candidate read, so the items locked here provably belong to the same
	// atomic instant as the decision to abandon.
	var itemIDs []string
	if err := json.Unmarshal([]byte(session.ItemIdsJson), &itemIDs); err != nil {
		return false, fmt.Errorf("parsing item_ids_json for session %s: %w", session.ID, err)
	}
	for _, itemID := range itemIDs {
		if _, err := txQueries.MarkCanonicalItemLocked(ctx, itemID); err != nil {
			// The item is no longer CheckedOut. Inside this transaction, after
			// the session compare-and-swap succeeded, that cannot be a race -
			// it is a pre-existing inconsistency (an item already Consumed,
			// Locked or freed by some earlier partial path). Skip it and still
			// close the session: unlike Reconcile, which can fail loudly
			// because this sweep is its backstop, the sweep has no backstop of
			// its own. Aborting here would leave the session Active forever,
			// retried and failing every tick, with its remaining items stranded
			// CheckedOut and no admin tooling in Phase 1 to free them.
			if errors.Is(err, sql.ErrNoRows) {
				continue
			}
			return false, err
		}
	}
	if err := tx.Commit(); err != nil {
		return false, err
	}
	return true, nil
}

// StartAbandonSweeper runs SweepAbandonedSessions on a fixed interval until
// ctx is cancelled. Intended to be launched with `go StartAbandonSweeper(...)`
// from main.go - it never returns on its own.
func StartAbandonSweeper(ctx context.Context, sqlDB *sql.DB, q *db.Queries, interval, timeout time.Duration) {
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			// A sweep can partially succeed (see SweepAbandonedSessions), so
			// the count and the error are both reported - never one instead of
			// the other.
			count, err := SweepAbandonedSessions(ctx, sqlDB, q, timeout)
			if count > 0 {
				log.Printf("abandon sweep: flipped %d stale session(s) to Abandoned", count)
			}
			if err != nil {
				log.Printf("abandon sweep failed: %v", err)
			}
		}
	}
}
