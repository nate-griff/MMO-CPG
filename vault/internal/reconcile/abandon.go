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

// SweepAbandonedSessions flips any 'Active' checkout session that looks
// abandoned to 'Abandoned', reconciling its items so they're excluded from
// any new checkout until a manual reconciliation step runs - see
// Architecture section 4's crash/abandon case and the spec's stated Phase 1
// scope cut (no admin unlock tooling yet; a Locked item is fixed via direct
// DB access). It returns the number of sessions actually flipped.
//
// "Abandoned" is judged by two independent rules (rc.2 stabilization B2 and
// Should-fix #1 - both live in this one function because B2 needs a second
// timeout and Should-fix #1's grace period is a clamp on one of the two
// resulting cutoffs, so computing them side by side here is easier to get
// right than duplicating the shared setup in two separate call sites):
//
//  1. A session that has heartbeated at least once is stale once
//     last_heartbeat_at is older than heartbeatTimeout (a few minutes - once
//     a live game has proven it's there, going quiet really does mean it's
//     gone). Its items are Locked: they were live in a game the vault lost
//     contact with, so their true state is unknown.
//  2. A session that has NEVER heartbeated is stale only once started_at is
//     older than the much longer neverHeartbeatTimeout. The dashboard - the
//     only place checkout sessions are actually created in Phase 1 - never
//     calls the heartbeat endpoint at all, so a player who checks an item
//     out before launching the game must not be judged by rule 1's short
//     window (that was B2: it permanently Locked a perfectly normal
//     dashboard checkout's items 5 minutes after checkout, with no
//     admin-unlock tooling to recover them). A session that matches this rule
//     is taken never to have handed anything to a live game, so its items are
//     returned straight to Stored instead of Locked - see sweepSession. That
//     holds only because an adapter must heartbeat before it hands out the
//     first item of a claim, and give nothing if that heartbeat fails (#119).
//
// Only heartbeatCutoff is clamped to this process's own start time
// (Should-fix #1; see graceAdjustedCutoff). neverHeartbeatCutoff is not: the
// restart-ambiguity Should-fix #1 protects against ("did the client die, or
// was the vault just unreachable?") only exists because heartbeats stop
// arriving at the vault during an outage regardless of whether the client is
// fine - that is specifically evidence gathered *by this process* that a
// restart can invalidate. started_at is not evidence gathered by this
// process at all; it is a fact about the real world (when the dashboard
// checkout happened) that a vault restart has no bearing on. A session that
// was never going to heartbeat anyway isn't rendered ambiguous by the vault
// restarting, so clamping neverHeartbeatCutoff to processStartedAt would only
// ever stretch B2's window (differently on every restart, since it depends on
// how much of the window had already elapsed) with no corresponding safety
// benefit.
func SweepAbandonedSessions(ctx context.Context, sqlDB *sql.DB, q *db.Queries, processStartedAt time.Time, heartbeatTimeout, neverHeartbeatTimeout time.Duration) (int, error) {
	// UTC, not local time: the staleness comparison happens in SQLite, which
	// stores these timestamps as text and writes heartbeats with
	// CURRENT_TIMESTAMP - always UTC. A local cutoff on a host east of UTC
	// would look later than it is and sweep live sessions early; west of UTC
	// it would never sweep anything. (Same trap adapterlink.go documents for
	// device_links.expires_at.)
	now := time.Now().UTC()
	heartbeatCutoff := graceAdjustedCutoff(now, processStartedAt, heartbeatTimeout)
	neverHeartbeatCutoff := now.Add(-neverHeartbeatTimeout)
	candidates, err := q.ListStaleActiveSessions(ctx, db.ListStaleActiveSessionsParams{
		// last_heartbeat_at is a nullable column, so sqlc types this
		// parameter sql.NullTime even though it's always supplied - wrap it
		// rather than leave it a bare time.Time (see queries.sql's comment on
		// this query for the column-nullability rule sqlc infers from).
		HeartbeatCutoff:      sql.NullTime{Time: heartbeatCutoff, Valid: true},
		NeverHeartbeatCutoff: neverHeartbeatCutoff,
	})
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
		flipped, err := sweepSession(ctx, sqlDB, q, candidate.ID, heartbeatCutoff, neverHeartbeatCutoff)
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

// graceAdjustedCutoff computes one branch's staleness cutoff, but refuses to
// let a process's own recent restart count against a session (rc.2
// stabilization Should-fix #1).
//
// The naive fix suggested by the initial review - cutoff := max(now-timeout,
// processStartedAt) - is backwards. Substitute a concrete case: process
// restarts at T0, first tick fires at T0+60s (main.go's ticker interval),
// heartbeatTimeout is 5 minutes, and a session heartbeated at T0-2min (2
// minutes before the restart - clearly still alive). That formula gives
// cutoff = max(T0-4min, T0) = T0, and T0-2min < T0 is true, so the session
// gets flagged - MORE aggressively than the unfixed sweeper, not less,
// because pushing the cutoff to a more recent instant only ever makes the "<
// cutoff" staleness test easier to satisfy.
//
// What actually gives a restarted process a fair grace period is pinning the
// cutoff at processStartedAt-timeout - exactly where it would have sat the
// instant the process started - for as long as the process has been up less
// than timeout, then letting it resume tracking now-timeout normally once
// that grace window has elapsed:
//
//   - Same example: cutoff = T0-5min. T0-2min is not older than that, so the
//     live session is correctly left alone. A session that was already
//     stale by more than a full timeout measured from process start itself
//     (its evidence predates the restart entirely) is still caught
//     immediately - only sessions whose staleness is wholly or partly
//     explained by the process having just come back up get protected.
//   - Once now has advanced timeout past processStartedAt, this returns
//     exactly now.Add(-timeout): indistinguishable from having no grace
//     period at all, which is what keeps this from changing behavior for a
//     long-running process evaluating a session that has genuinely gone
//     quiet.
func graceAdjustedCutoff(now, processStartedAt time.Time, timeout time.Duration) time.Time {
	if now.Sub(processStartedAt) < timeout {
		return processStartedAt.Add(-timeout)
	}
	return now.Add(-timeout)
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
func sweepSession(ctx context.Context, sqlDB *sql.DB, q *db.Queries, sessionID string, heartbeatCutoff, neverHeartbeatCutoff time.Time) (bool, error) {
	tx, err := sqlDB.BeginTx(ctx, nil)
	if err != nil {
		return false, err
	}
	defer tx.Rollback()
	txQueries := q.WithTx(tx)

	// MarkCheckoutSessionAbandoned re-evaluates the full staleness predicate
	// against the same cutoffs the candidate read used. sql.ErrNoRows means the
	// session stopped being stale-and-Active underneath us - the mod
	// reconciled it, or heartbeat to prove it is alive - so this sweep lost the
	// race and must abort cleanly, leaving the row exactly as the winner left
	// it. That is a normal outcome, not an error: the next tick re-evaluates.
	session, err := txQueries.MarkCheckoutSessionAbandoned(ctx, db.MarkCheckoutSessionAbandonedParams{
		ID:                   sessionID,
		HeartbeatCutoff:      sql.NullTime{Time: heartbeatCutoff, Valid: true},
		NeverHeartbeatCutoff: neverHeartbeatCutoff,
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

	// session.LastHeartbeatAt tells us which branch of the predicate matched
	// (see MarkCheckoutSessionAbandoned's doc comment): NULL means this
	// session never heartbeated at all, so it provably never handed anything
	// to a live game (B2) - its items go straight back to Stored rather than
	// being stranded Locked with no admin-unlock tooling in Phase 1. A
	// non-NULL value means it heartbeated at some point and then went quiet
	// past heartbeatCutoff, so its true in-game state is unknown and it must
	// be Locked, exactly as before this fix.
	neverHeartbeated := !session.LastHeartbeatAt.Valid
	for _, itemID := range itemIDs {
		var itemErr error
		if neverHeartbeated {
			_, itemErr = txQueries.UpdateCanonicalItemReconciled(ctx, db.UpdateCanonicalItemReconciledParams{
				ID: itemID, VaultState: "Stored",
			})
		} else {
			_, itemErr = txQueries.MarkCanonicalItemLocked(ctx, itemID)
		}
		if itemErr != nil {
			// The item is no longer CheckedOut. Inside this transaction, after
			// the session compare-and-swap succeeded, that cannot be a race -
			// it is a pre-existing inconsistency (an item already Consumed,
			// Locked or freed by some earlier partial path). Skip it and still
			// close the session: unlike Reconcile, which can fail loudly
			// because this sweep is its backstop, the sweep has no backstop of
			// its own. Aborting here would leave the session Active forever,
			// retried and failing every tick, with its remaining items stranded
			// CheckedOut and no admin tooling in Phase 1 to free them.
			if errors.Is(itemErr, sql.ErrNoRows) {
				continue
			}
			return false, itemErr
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
//
// processStartedAt (Should-fix #1) is captured once, here, at the moment the
// sweeper actually starts running - not per-tick - so every tick agrees on
// how long this process has been up and graceAdjustedCutoff's grace period
// counts down consistently across the whole process lifetime.
func StartAbandonSweeper(ctx context.Context, sqlDB *sql.DB, q *db.Queries, interval, heartbeatTimeout, neverHeartbeatTimeout time.Duration) {
	processStartedAt := time.Now().UTC()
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
			count, err := SweepAbandonedSessions(ctx, sqlDB, q, processStartedAt, heartbeatTimeout, neverHeartbeatTimeout)
			if count > 0 {
				log.Printf("abandon sweep: flipped %d stale session(s) to Abandoned", count)
			}
			if err != nil {
				log.Printf("abandon sweep failed: %v", err)
			}
		}
	}
}
