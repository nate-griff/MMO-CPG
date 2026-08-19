package auth

import (
	"database/sql"
	"path/filepath"
	"testing"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

// concurrencyDsnPragmas/concurrencyMaxOpenConns duplicate
// cmd/vault/main.go's dsnPragmas and maxOpenConns constants (see the
// identically-named duplication and rationale in
// internal/api/sessions_concurrency_test.go — main.go's package can't be
// imported from here either). Keep in sync if either changes.
const (
	concurrencyDsnPragmas   = "?_journal_mode=WAL&_busy_timeout=5000&_foreign_keys=on&_txlock=immediate"
	concurrencyMaxOpenConns = 10
)

func newMultiConnTestQueries(t *testing.T) (*db.Queries, *sql.DB) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "test.db")
	sqlDB, err := sql.Open("sqlite", path+concurrencyDsnPragmas)
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	t.Cleanup(func() { sqlDB.Close() })
	sqlDB.SetMaxOpenConns(concurrencyMaxOpenConns)
	if err := migrations.Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}
	return db.New(sqlDB), sqlDB
}

// TestConcurrentCreatePlayerRaceRecoversInsteadOfFailing is the regression
// test for the discord.go finding from issue #80's follow-up review: two
// logins for the same Discord account (a double-click, or a client retry
// racing its own original request) can now genuinely race
// createPlayerWithEconomyDefaults's INSERT under MaxOpenConns > 1. Unlike
// sessions.go's Create, this transaction's first statement is the write
// itself, so the loser reliably gets SQLITE_CONSTRAINT_UNIQUE on
// players.discord_id (confirmed during development: forcing this exact race
// 10/10 times against the real schema/queries never produced anything else,
// though Callback's recovery no longer gates on that specific code — see its
// comment) — the caller's recovery-by-re-read in Callback exists to turn
// that into a successful login instead of a 500.
//
// This calls createPlayerWithEconomyDefaults directly (same package) rather
// than driving the full HTTP Callback handler, since Callback's OAuth
// token-exchange/user-info round trip would need per-request state
// bookkeeping against a fake Discord server that adds real complexity without
// adding coverage of the mechanism this test exists to pin — the two
// concurrent logins racing INSIDE Callback both terminate in exactly this
// call.
func TestConcurrentCreatePlayerRaceRecoversInsteadOfFailing(t *testing.T) {
	for iter := 0; iter < 10; iter++ {
		queries, sqlDB := newMultiConnTestQueries(t)
		h := &Handlers{Queries: queries, DB: sqlDB}

		start := make(chan struct{})
		type result struct {
			player db.Player
			err    error
		}
		resultA := make(chan result, 1)
		resultB := make(chan result, 1)
		run := func(username string, out chan<- result) {
			<-start
			player, err := h.createPlayerWithEconomyDefaults(t.Context(), "same-discord-id", username, "")
			if err != nil {
				// Always re-check on any error, matching Callback's fix (no
				// longer gated on a specific SQLite error code — see
				// discord.go's comment at this call site for why).
				if recovered, findErr := h.Queries.GetPlayerByDiscordID(t.Context(), "same-discord-id"); findErr == nil {
					player, err = recovered, nil
				}
			}
			out <- result{player: player, err: err}
		}
		go run("first-login", resultA)
		go run("second-login", resultB)
		close(start)
		a := <-resultA
		b := <-resultB

		if a.err != nil {
			t.Fatalf("iter %d: request A failed instead of recovering: %v", iter, a.err)
		}
		if b.err != nil {
			t.Fatalf("iter %d: request B failed instead of recovering: %v", iter, b.err)
		}
		if a.player.ID != b.player.ID {
			t.Fatalf("iter %d: expected both concurrent logins to converge on the same player row, got %q and %q", iter, a.player.ID, b.player.ID)
		}

		// Exactly one player row for this discord_id, with its wallet and
		// vault capacity intact (createPlayerWithEconomyDefaults's own
		// atomicity, unaffected by this fix) — not two half-created players.
		var playerCount int
		if err := sqlDB.QueryRow(`SELECT COUNT(*) FROM players WHERE discord_id = ?`, "same-discord-id").Scan(&playerCount); err != nil {
			t.Fatalf("iter %d: counting players: %v", iter, err)
		}
		if playerCount != 1 {
			t.Fatalf("iter %d: expected exactly 1 player row for the raced discord_id, got %d", iter, playerCount)
		}
		var walletCount int
		if err := sqlDB.QueryRow(`SELECT COUNT(*) FROM wallets WHERE player_id = ?`, a.player.ID).Scan(&walletCount); err != nil {
			t.Fatalf("iter %d: counting wallets: %v", iter, err)
		}
		if walletCount != 1 {
			t.Fatalf("iter %d: expected exactly 1 wallet for the winning player, got %d", iter, walletCount)
		}
	}
}

// TestConcurrentCreatePlayerRaceWithoutRecoveryWouldHaveFailed is the
// "before" side of the proof, mirroring
// TestCreateInsertRaceWithoutConflictDetectionWouldHaveReturned500's
// approach in internal/api: the same forced race, but the loser's handling
// omits the isPlayerDiscordIDConflict recovery entirely (matching
// discord.go's Callback before this follow-up), to show the exact scenario
// really did fail before the fix.
func TestConcurrentCreatePlayerRaceWithoutRecoveryWouldHaveFailed(t *testing.T) {
	queries, sqlDB := newMultiConnTestQueries(t)
	h := &Handlers{Queries: queries, DB: sqlDB}

	start := make(chan struct{})
	resultA := make(chan error, 1)
	resultB := make(chan error, 1)
	run := func(username string, out chan<- error) {
		<-start
		_, err := h.createPlayerWithEconomyDefaults(t.Context(), "same-discord-id", username, "")
		// Pre-fix Callback: no isPlayerDiscordIDConflict check at all, any
		// error is fatal.
		out <- err
	}
	go run("first-login", resultA)
	go run("second-login", resultB)
	close(start)
	errA := <-resultA
	errB := <-resultB

	t.Logf("pre-fix-shaped handling: A err=%v, B err=%v", errA, errB)
	succeeded, failed := 0, 0
	for _, e := range []error{errA, errB} {
		if e == nil {
			succeeded++
		} else {
			failed++
		}
	}
	if succeeded != 1 || failed != 1 {
		t.Fatalf("expected exactly one success and one failure without the recovery fix, got succeeded=%d failed=%d (A=%v B=%v)", succeeded, failed, errA, errB)
	}
}
