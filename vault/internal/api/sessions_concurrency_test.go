package api

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"sync"
	"testing"
	"testing/fstest"
	"time"

	"github.com/alexedwards/scs/v2"
	"golang.org/x/oauth2"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

// concurrencyDsnPragmas/concurrencyMaxOpenConns duplicate cmd/vault/main.go's
// dsnPragmas and maxOpenConns constants. They can't be imported directly —
// main.go lives in package main, which nothing else can import — so this is
// a deliberate, commented duplication. Keep it in sync with main.go if either
// changes; db_pool_test.go duplicates the same shape for the same reason.
const (
	concurrencyDsnPragmas   = "?_journal_mode=WAL&_busy_timeout=5000&_foreign_keys=on&_txlock=immediate"
	concurrencyMaxOpenConns = 10
)

// newMultiConnTestRouter is newTestRouter's multi-connection counterpart.
// newTestRouter (router_test.go) deliberately mirrors the *old*
// SetMaxOpenConns(1) production config for the many tests that don't care
// about real concurrency; the tests in this file specifically need the *new*
// production config (WAL + busy_timeout + a real connection pool) because
// they're testing what changes once MaxOpenConns > 1.
func newMultiConnTestRouter(t *testing.T) (http.Handler, *scs.SessionManager, *db.Queries, *sql.DB) {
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

	queries := db.New(sqlDB)
	sessions := scs.New()
	authHandlers := auth.NewHandlers(&oauth2.Config{}, sessions, queries, sqlDB)
	testFS := fstest.MapFS{"index.html": &fstest.MapFile{Data: []byte(`<!doctype html><title>MMO CPG</title>`)}}
	router := NewRouter(Dependencies{
		Auth:          authHandlers,
		Sessions:      sessions,
		Queries:       queries,
		DB:            sqlDB,
		StaticHandler: NewStaticHandler(testFS),
	})
	return router, sessions, queries, sqlDB
}

// TestConcurrentCreateRaceResolvesWithoutReachingInsertFallback replaces two
// tests this issue (#86) retired: TestCreateInsertRaceIsResolvedAsConflictNotServerError
// and TestCreateInsertRaceWithoutConflictDetectionWouldHaveReturned500 (see
// git history / sdd/issue-80-report.md's follow-up for what they used to do).
// Both relied on a technique that no longer works: BeginTx both sides, run
// each side's pre-check read, synchronize on a two-way barrier, THEN race the
// INSERTs -- deterministically forcing the narrow INSERT-vs-INSERT window a
// real double-submit could land in under the old deferred-locking default.
//
// That technique assumed both BeginTx calls return immediately, which was
// true under deferred locking (a transaction doesn't contend for SQLite's
// write lock until its first write). It is no longer true: cmd/vault's
// dsnPragmas now sets _txlock=immediate (issue #86), so BeginTx itself
// executes "begin immediate" and blocks -- subject to busy_timeout -- if
// another transaction already holds the write lock. Confirmed directly while
// investigating this issue (not assumed): forcing the exact old barrier
// pattern under the new DSN reliably deadlocks. The loser's BeginTx can never
// return to reach the barrier and signal the winner; the winner sits at the
// barrier waiting for a signal that can now only come after the loser
// unblocks, which itself only happens after the winner commits -- which the
// winner won't do, because it's stuck waiting at the barrier. There is no
// way to force two transactions to both be "inside" a live transaction at
// the same instant under BEGIN IMMEDIATE for the same contended lock; by
// definition only one can hold it at a time.
//
// That is itself the answer to this issue's open question -- whether
// sessions.go Create's post-CreateCheckoutSession-failure fallback (added in
// issue #80's follow-up) is still reachable for the race it was built for:
// under BEGIN IMMEDIATE, the loser of a concurrent Create for the same
// (player, game) blocks at BeginTx until the winner's entire transaction,
// commit included, has finished. By the time the loser's BeginTx returns,
// the winner's row is already durable and visible, so the loser's own
// pre-check (GetActiveCheckoutSessionByPlayerAndGame, run immediately after
// BeginTx returns) finds it and returns the standard clean 409 -- the same
// path a non-racing second request already takes. The loser structurally
// cannot reach CreateCheckoutSession's INSERT at all for this specific
// collision, so the post-INSERT-failure fallback cannot be entered by it
// either.
//
// This test proves that empirically rather than asserting it from reasoning
// alone: it races two goroutines through the real Create sequence with only
// a plain `<-start` synchronization (no artificial checkpoint forcing an
// ordering the new lock mode can't support), instruments whether either side
// ever reaches the fallback branch, and runs enough iterations for that
// measurement to be meaningful. It also keeps the behavioral assertion the
// old tests carried: whichever way the race resolves, it must be exactly one
// 200 and one 409, never a 500.
func TestConcurrentCreateRaceResolvesWithoutReachingInsertFallback(t *testing.T) {
	const iterations = 200

	type outcome struct {
		status          int // 200, 409, or 500 -- mirrors the HTTP status Create would send
		id              string
		reachedFallback bool // true if this side's CreateCheckoutSession failed and it entered the post-failure re-check loop
		fallbackFound   bool // true if that re-check loop found the winner and recovered (only meaningful when reachedFallback)
	}
	var fallbackEntered, fallbackRecovered, fallbackFellThrough int

	for iter := 0; iter < iterations; iter++ {
		path := filepath.Join(t.TempDir(), fmt.Sprintf("race-%d.db", iter))
		sqlDB, err := sql.Open("sqlite", path+concurrencyDsnPragmas)
		if err != nil {
			t.Fatal(err)
		}
		sqlDB.SetMaxOpenConns(concurrencyMaxOpenConns)
		if err := migrations.Run(sqlDB); err != nil {
			t.Fatal(err)
		}
		queries := db.New(sqlDB)
		if _, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"}); err != nil {
			t.Fatal(err)
		}

		start := make(chan struct{})
		run := func(sessionID string) outcome {
			<-start
			tx, err := sqlDB.BeginTx(t.Context(), nil)
			if err != nil {
				t.Fatalf("BeginTx: %v", err)
			}
			defer tx.Rollback()
			txQueries := queries.WithTx(tx)

			// Exactly Create's pre-check: GetActiveCheckoutSessionByPlayerAndGame.
			// Under BEGIN IMMEDIATE, whichever goroutine's BeginTx above
			// unblocked second (having waited out the other's whole
			// transaction) will typically find a row right here.
			if existing, err := txQueries.GetActiveCheckoutSessionByPlayerAndGame(t.Context(), db.GetActiveCheckoutSessionByPlayerAndGameParams{
				PlayerID: "player-1", GameID: "minecraft",
			}); err == nil {
				return outcome{status: http.StatusConflict, id: existing.ID}
			} else if !errors.Is(err, sql.ErrNoRows) {
				t.Fatalf("pre-check: unexpected error %v", err)
			}

			// Exactly Create's write.
			session, err := txQueries.CreateCheckoutSession(t.Context(), db.CreateCheckoutSessionParams{
				ID: sessionID, PlayerID: "player-1", GameID: "minecraft", ItemIdsJson: "[]",
			})
			if err != nil {
				// Exactly sessions.go Create's post-failure fallback --
				// duplicated here (not calling into sessions.go) so this test
				// can instrument reachability without touching production
				// code. See sessions.go's comment at this call site for the
				// full history of why this loop exists and what issue #86
				// found about it.
				const (
					recheckBudget     = 500 * time.Millisecond
					recheckMaxBackoff = 32 * time.Millisecond
				)
				var existing db.CheckoutSession
				var findErr error
				deadline := time.Now().Add(recheckBudget)
				for backoff := time.Millisecond; ; backoff = min(backoff*2, recheckMaxBackoff) {
					existing, findErr = queries.GetActiveCheckoutSessionByPlayerAndGame(t.Context(), db.GetActiveCheckoutSessionByPlayerAndGameParams{
						PlayerID: "player-1", GameID: "minecraft",
					})
					if findErr == nil {
						return outcome{status: http.StatusConflict, id: existing.ID, reachedFallback: true, fallbackFound: true}
					}
					if !errors.Is(findErr, sql.ErrNoRows) || time.Now().After(deadline) {
						break
					}
					time.Sleep(backoff)
				}
				return outcome{status: http.StatusInternalServerError, reachedFallback: true}
			}
			if err := tx.Commit(); err != nil {
				t.Fatalf("Commit: %v", err)
			}
			return outcome{status: http.StatusOK, id: session.ID}
		}

		resultA := make(chan outcome, 1)
		resultB := make(chan outcome, 1)
		go func() { resultA <- run("session-a") }()
		go func() { resultB <- run("session-b") }()
		close(start)
		a := <-resultA
		b := <-resultB
		sqlDB.Close()

		for _, o := range []outcome{a, b} {
			if o.reachedFallback {
				fallbackEntered++
				if o.fallbackFound {
					fallbackRecovered++
				} else {
					fallbackFellThrough++
				}
			}
		}

		statuses := []int{a.status, b.status}
		var got200, got409 int
		for _, s := range statuses {
			switch s {
			case http.StatusOK:
				got200++
			case http.StatusConflict:
				got409++
			case http.StatusInternalServerError:
				t.Fatalf("iter %d: got a 500-equivalent outcome (a=%+v b=%+v) -- the race was not resolved as a conflict", iter, a, b)
			}
		}
		if got200 != 1 || got409 != 1 {
			t.Fatalf("iter %d: expected exactly one 200 and one 409, got a=%+v b=%+v", iter, a, b)
		}
		// The 409's id must be the winner's real session id, matching the
		// same {"error":..., "id":...} shape the pre-check path already sends.
		winnerID := a.id
		if a.status != http.StatusOK {
			winnerID = b.id
		}
		conflictID := a.id
		if a.status != http.StatusConflict {
			conflictID = b.id
		}
		if conflictID != winnerID {
			t.Fatalf("iter %d: 409 carried id %q, expected the winner's real session id %q", iter, conflictID, winnerID)
		}
	}

	t.Logf("across %d iterations (%d goroutine-runs): the post-INSERT-failure fallback was entered %d times "+
		"(recovered via re-check %d times, fell through to 500 %d times)",
		iterations, iterations*2, fallbackEntered, fallbackRecovered, fallbackFellThrough)
	if fallbackEntered != 0 {
		t.Logf("NOTE: the fallback WAS reached %d time(s) -- contrary to this issue's reasoning that BEGIN IMMEDIATE "+
			"makes it unreachable for this race. This is exactly the kind of surprising result issue #86 asked to be "+
			"reported honestly rather than reasoned away -- see sdd/issue-86-report.md.", fallbackEntered)
	}
}

// TestConcurrentCreateForSameGameNeverReturns500 drives the real HTTP handler
// (not a replica of its logic) with genuinely overlapping goroutines, the way
// a laggy client double-click or a client-side retry racing its own original
// request would in production. Across many trials this almost always
// resolves via the existing active-session pre-check (see
// TestCreateInsertRaceIsResolvedAsConflictNotServerError's comment for why
// that specific INSERT-vs-INSERT race needs to be forced deterministically
// to reproduce reliably) -- but this test's job is the end-to-end behavioral
// contract, not pinning that one mechanism: however the race resolves, it
// must never surface as a 500.
func TestConcurrentCreateForSameGameNeverReturns500(t *testing.T) {
	const iterations = 100
	for iter := 0; iter < iterations; iter++ {
		router, sessions, queries, sqlDB := newMultiConnTestRouter(t)
		player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
		if err != nil {
			t.Fatalf("CreatePlayer: %v", err)
		}
		if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-1", player.ID); err != nil {
			t.Fatalf("seeding item-1: %v", err)
		}
		if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-2", player.ID); err != nil {
			t.Fatalf("seeding item-2: %v", err)
		}
		cookie := seedSession(t, sessions, player.ID)

		start := make(chan struct{})
		var wg sync.WaitGroup
		codes := make([]int, 2)
		fire := func(idx int, itemID string) {
			defer wg.Done()
			body, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": []string{itemID}})
			req := httptest.NewRequest(http.MethodPost, "/api/sessions", bytes.NewReader(body))
			req.AddCookie(cookie)
			rec := httptest.NewRecorder()
			<-start
			router.ServeHTTP(rec, req)
			codes[idx] = rec.Code
		}
		wg.Add(2)
		go fire(0, "item-1")
		go fire(1, "item-2")
		close(start)
		wg.Wait()

		for _, code := range codes {
			if code == http.StatusInternalServerError {
				t.Fatalf("iter %d: got a 500 from a concurrent Create for the same (player, game): codes=%v", iter, codes)
			}
		}
		got200, got409 := 0, 0
		for _, code := range codes {
			switch code {
			case http.StatusOK:
				got200++
			case http.StatusConflict:
				got409++
			}
		}
		if got200 != 1 || got409 != 1 {
			t.Fatalf("iter %d: expected exactly one 200 and one 409, got codes=%v", iter, codes)
		}
	}
}

// TestCreateReleasesWriteLockBeforeInsertFailureRetryLoop is Should-fix #2:
// before the fix, Create's post-INSERT-failure retry loop (sessions.go, the
// big comment above `const recheckBudget`) ran with its transaction still
// open. Under dsnPragmas' _txlock=immediate, BeginTx acquires SQLite's one
// write lock immediately, and that transaction's `defer tx.Rollback()` only
// fires when Create itself returns -- so every unrelated writer anywhere in
// the process (including TouchAdapterToken on every adapter-authenticated
// request) had to queue behind up to ~500ms of the loop's own sleeping and
// re-checking on every occurrence of this branch, not just the moment of the
// original INSERT failure.
//
// Reaching this branch via a genuine (player, game) race is exactly what
// TestConcurrentCreateRaceResolvesWithoutReachingInsertFallback (above) shows
// is now rare-to-unreachable under _txlock=immediate -- so this test forces
// it deterministically instead, with a trigger that fails every INSERT into
// checkout_sessions on this test's own dedicated database, independent of any
// race. That lets the assertion be about the one thing Should-fix #2
// actually changed -- whether the write lock is held across the retry loop
// -- rather than about whether the branch is reached at all.
func TestCreateReleasesWriteLockBeforeInsertFailureRetryLoop(t *testing.T) {
	router, sessions, queries, sqlDB := newMultiConnTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-1", player.ID); err != nil {
		t.Fatalf("seeding item-1: %v", err)
	}

	// BEFORE INSERT (not INSTEAD OF) so the trigger's RAISE(ABORT, ...)
	// undoes just this one attempted row -- exactly like a real UNIQUE
	// constraint violation on the INSERT itself -- rather than skipping the
	// statement silently. Unconditional (no WHEN) is safe here: this test
	// gets its own fresh, isolated database from newMultiConnTestRouter, and
	// never needs a checkout_sessions row to actually land.
	if _, err := sqlDB.Exec(`
		CREATE TRIGGER force_checkout_session_insert_failure
		BEFORE INSERT ON checkout_sessions
		BEGIN
			SELECT RAISE(ABORT, 'forced failure for TestCreateReleasesWriteLockBeforeInsertFailureRetryLoop');
		END;
	`); err != nil {
		t.Fatalf("installing failure trigger: %v", err)
	}

	cookie := seedSession(t, sessions, player.ID)

	createDone := make(chan int, 1)
	go func() {
		// A real, currently-eligible game id (minecraft's import rules are
		// seeded by migrations) -- Create must clear the eligibility
		// re-check on its way to the INSERT the trigger above will fail, or
		// this would 400 there instead of ever reaching the retry loop.
		body, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": []string{"item-1"}})
		req := httptest.NewRequest(http.MethodPost, "/api/sessions", bytes.NewReader(body))
		req.AddCookie(cookie)
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, req)
		createDone <- rec.Code
	}()

	// Give Create's goroutine time to clear BeginTx, its item/eligibility
	// reads, and the active-session pre-check, and reach the
	// always-failing INSERT -- landing it inside the retry loop. The retry
	// loop's own re-check can never find a session (the trigger fails
	// every attempt, so nothing is ever actually inserted), so pre-fix it
	// holds the write lock for the loop's entire ~500ms recheckBudget
	// before Create finally gives up and responds 500.
	time.Sleep(20 * time.Millisecond)

	unrelatedStart := time.Now()
	if _, err := sqlDB.Exec(`UPDATE canonical_items SET quantity = quantity WHERE id = 'item-1'`); err != nil {
		t.Fatalf("unrelated write failed: %v", err)
	}
	unrelatedElapsed := time.Since(unrelatedStart)

	code := <-createDone
	if code != http.StatusInternalServerError {
		t.Fatalf("expected the forced INSERT failure to fall through to 500 once the retry budget is exhausted, got %d", code)
	}

	// The fix: Create must release its transaction's write lock (via an
	// explicit Rollback) before entering the retry loop, not hold it until
	// the deferred Rollback fires when the whole handler returns. A 200ms
	// ceiling leaves generous room above ordinary scheduling noise while
	// staying far below the ~500ms this write would have to wait if the
	// lock were held for the retry loop's whole budget, so this cleanly
	// distinguishes the two.
	if unrelatedElapsed > 200*time.Millisecond {
		t.Fatalf("unrelated write took %v while Create's retry loop was in flight -- expected it to complete quickly because "+
			"Create must release its transaction's write lock before entering the retry loop's sleep/backoff, not hold it for "+
			"the whole ~500ms recheckBudget", unrelatedElapsed)
	}
}
