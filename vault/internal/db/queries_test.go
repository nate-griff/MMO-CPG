package db

import (
	"context"
	"database/sql"
	"errors"
	"path/filepath"
	"testing"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

func TestListItemsByOwnerReturnsNilForNoRows(t *testing.T) {
	path := filepath.Join(t.TempDir(), "test.db")
	sqlDB, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	defer sqlDB.Close()
	if err := migrations.Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}

	q := New(sqlDB)
	player, err := q.CreatePlayer(context.Background(), CreatePlayerParams{
		ID:        "p1",
		DiscordID: "d1",
		Username:  "tester",
	})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}

	items, err := q.ListItemsByOwner(context.Background(), player.ID)
	if err != nil {
		t.Fatalf("ListItemsByOwner: %v", err)
	}
	if items != nil {
		t.Fatalf("expected nil slice for zero rows, got %#v", items)
	}
}

// TestUpdateCheckoutSessionReconciledRequiresActive is the compare-and-swap
// regression test for issue #102: UpdateCheckoutSessionReconciled used to be a
// blind :exec write, correct only because cmd/vault's _txlock=immediate DSN
// pragma serialises every writer against the abandon sweeper -- a guarantee
// resting on a connection-string parameter rather than the statement itself.
// This proves the statement now guards itself the same way its siblings
// (UpdateCanonicalItemCheckedOut, UpdateCanonicalItemReconciled,
// MarkCheckoutSessionAbandoned) do: a session that is not 'Active' -- because
// some other path, e.g. the abandon sweep, already moved it -- must be left
// untouched and reported as sql.ErrNoRows, not silently overwritten back to
// Reconciled.
func TestUpdateCheckoutSessionReconciledRequiresActive(t *testing.T) {
	q, sqlDB := newCheckoutSessionTestQueries(t)
	player, err := q.CreatePlayer(context.Background(), CreatePlayerParams{ID: "p1", DiscordID: "d1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	session, err := q.CreateCheckoutSession(context.Background(), CreateCheckoutSessionParams{
		ID: "session-1", PlayerID: player.ID, GameID: "minecraft", ItemIdsJson: "[]",
	})
	if err != nil {
		t.Fatalf("CreateCheckoutSession: %v", err)
	}

	// Force the session out of Active without going through Reconcile or the
	// abandon sweep -- simulating "some other path already moved this row" the
	// same way TestMarkCanonicalItemLockedRequiresCheckedOut simulates it for
	// the canonical_items CAS.
	if _, err := sqlDB.Exec(`UPDATE checkout_sessions SET status = 'Abandoned' WHERE id = ?`, session.ID); err != nil {
		t.Fatalf("forcing session Abandoned: %v", err)
	}

	if _, err := q.UpdateCheckoutSessionReconciled(context.Background(), session.ID); !errors.Is(err, sql.ErrNoRows) {
		t.Fatalf("expected sql.ErrNoRows for a session that is not Active, got %v", err)
	}

	// And the row itself must be untouched -- still Abandoned, not flipped to
	// Reconciled by a write that should have matched zero rows.
	row := sqlDB.QueryRow(`SELECT status FROM checkout_sessions WHERE id = ?`, session.ID)
	var status string
	if err := row.Scan(&status); err != nil {
		t.Fatalf("reading back status: %v", err)
	}
	if status != "Abandoned" {
		t.Fatalf("expected the row to stay Abandoned, got %q", status)
	}
}

// TestUpdateCheckoutSessionReconciledSucceedsForActiveSession is
// TestUpdateCheckoutSessionReconciledRequiresActive's positive counterpart:
// the CAS must still let the ordinary, uncontested case through and hand back
// the updated row (RETURNING *), matching the :one shape sqlc now generates
// for it.
func TestUpdateCheckoutSessionReconciledSucceedsForActiveSession(t *testing.T) {
	q, _ := newCheckoutSessionTestQueries(t)
	player, err := q.CreatePlayer(context.Background(), CreatePlayerParams{ID: "p1", DiscordID: "d1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	session, err := q.CreateCheckoutSession(context.Background(), CreateCheckoutSessionParams{
		ID: "session-1", PlayerID: player.ID, GameID: "minecraft", ItemIdsJson: "[]",
	})
	if err != nil {
		t.Fatalf("CreateCheckoutSession: %v", err)
	}
	if session.Status != "Active" {
		t.Fatalf("expected a freshly-created session to start Active, got %q", session.Status)
	}

	updated, err := q.UpdateCheckoutSessionReconciled(context.Background(), session.ID)
	if err != nil {
		t.Fatalf("UpdateCheckoutSessionReconciled: %v", err)
	}
	if updated.Status != "Reconciled" {
		t.Fatalf("expected status Reconciled, got %q", updated.Status)
	}
	if !updated.EndedAt.Valid {
		t.Fatalf("expected ended_at to be set, got %+v", updated.EndedAt)
	}
}

func newCheckoutSessionTestQueries(t *testing.T) (*Queries, *sql.DB) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "test.db")
	sqlDB, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	t.Cleanup(func() { sqlDB.Close() })
	if err := migrations.Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}
	return New(sqlDB), sqlDB
}
