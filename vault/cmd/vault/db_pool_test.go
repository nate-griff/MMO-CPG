package main

import (
	"database/sql"
	"path/filepath"
	"testing"
	"time"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

// newPoolTestDB opens a real, on-disk (not :memory:) SQLite database using
// exactly the DSN and pool settings main() uses -- dsnPragmas and
// maxOpenConns are the very constants main() itself builds sqlDB from, not a
// hand-copied string, so these tests exercise the actual production
// connection setup rather than a fixture that could quietly drift away from
// it. A real file is required, not :memory:, because WAL mode needs actual
// -wal/-shm sidecar files on disk; SQLite silently ignores _journal_mode=WAL
// for an in-memory database and falls back to a different journal mode.
//
// Migrations are run the same way main() runs them, then a dedicated table
// unrelated to the app schema is created for these tests to read and write,
// so the tests exercise the connection pool's behavior in isolation from any
// handler's actual query logic (out of scope for issue #80 -- see the
// brief).
func newPoolTestDB(t *testing.T) *sql.DB {
	t.Helper()
	path := filepath.Join(t.TempDir(), "pool_test.db")
	sqlDB, err := sql.Open("sqlite", path+dsnPragmas)
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	t.Cleanup(func() { sqlDB.Close() })
	sqlDB.SetMaxOpenConns(maxOpenConns)

	if err := migrations.Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}
	if _, err := sqlDB.Exec(`CREATE TABLE pool_probe (id INTEGER PRIMARY KEY, counter INTEGER NOT NULL)`); err != nil {
		t.Fatalf("creating probe table: %v", err)
	}
	if _, err := sqlDB.Exec(`INSERT INTO pool_probe (id, counter) VALUES (1, 0)`); err != nil {
		t.Fatalf("seeding probe row: %v", err)
	}
	return sqlDB
}

// TestConcurrentReadDoesNotWaitBehindSlowWrite is the regression test for
// issue #80 itself: a read must not queue behind an unrelated in-flight
// write transaction.
//
// One goroutine opens a write transaction, executes its write (so it holds
// SQLite's write lock), signals that it has started, and only then sleeps for
// writeHoldTime before committing -- the same "hold a transaction open with a
// deliberate delay" idea abandon_test.go and shop_concurrency_test.go use
// elsewhere in this package to force real overlap instead of hoping a race
// happens to line up. A second goroutine waits for that signal and then runs
// a plain read against sqlDB directly (not part of any transaction),
// timing it.
//
// Before this fix (SetMaxOpenConns(1), no WAL), this read could only ever
// have run after the write transaction released the pool's one physical
// connection -- i.e. after commit, at or beyond writeHoldTime. Asserting the
// read returns in well under writeHoldTime is exactly the assertion that
// would have failed against the old configuration: with one connection, the
// read has no other connection to run on and must wait for the writer to
// give the connection back, so its measured duration would have been >=
// writeHoldTime, not the small fraction this test requires.
func TestConcurrentReadDoesNotWaitBehindSlowWrite(t *testing.T) {
	const writeHoldTime = 2 * time.Second

	sqlDB := newPoolTestDB(t)

	writeStarted := make(chan struct{})
	writeDone := make(chan error, 1)
	go func() {
		tx, err := sqlDB.Begin()
		if err != nil {
			close(writeStarted)
			writeDone <- err
			return
		}
		defer tx.Rollback()

		// Executing the write here is what actually acquires SQLite's write
		// lock, before the signal fires -- see MarkCheckoutSessionAbandoned's
		// doc comment in internal/reconcile/abandon.go for why a write as the
		// transaction's first statement is what pins the lock acquisition
		// point.
		if _, err := tx.Exec(`UPDATE pool_probe SET counter = counter + 1 WHERE id = 1`); err != nil {
			close(writeStarted)
			writeDone <- err
			return
		}
		close(writeStarted)

		time.Sleep(writeHoldTime)
		writeDone <- tx.Commit()
	}()

	<-writeStarted

	readStart := time.Now()
	var counter int
	if err := sqlDB.QueryRow(`SELECT counter FROM pool_probe WHERE id = 1`).Scan(&counter); err != nil {
		t.Fatalf("concurrent read failed: %v", err)
	}
	readElapsed := time.Since(readStart)

	if err := <-writeDone; err != nil {
		t.Fatalf("write transaction failed: %v", err)
	}

	// Generous relative to writeHoldTime (well under half of it) while still
	// being generous in absolute terms for a slow CI box -- the point is
	// "returned promptly", not "returned in under N milliseconds".
	const maxAcceptableReadTime = 500 * time.Millisecond
	if readElapsed >= maxAcceptableReadTime {
		t.Fatalf("read took %s, expected well under %s (writer held its transaction for %s) -- "+
			"looks like the read queued behind the write instead of running concurrently",
			readElapsed, maxAcceptableReadTime, writeHoldTime)
	}
	t.Logf("concurrent read completed in %s while a write held its transaction open for %s", readElapsed, writeHoldTime)
}

// TestConcurrentWritersSerializeButBothSucceed is the busy_timeout
// regression test: WAL mode still allows only one writer at a time, so two
// truly concurrent write transactions against the same row must not both
// succeed instantly (that would mean they weren't actually serialized) and
// must not have the second one fail immediately with SQLITE_BUSY (that would
// mean busy_timeout isn't taking effect) -- it must block and then succeed
// once the first writer commits.
func TestConcurrentWritersSerializeButBothSucceed(t *testing.T) {
	const writeHoldTime = 1 * time.Second

	sqlDB := newPoolTestDB(t)

	firstStarted := make(chan struct{})
	firstDone := make(chan error, 1)
	go func() {
		tx, err := sqlDB.Begin()
		if err != nil {
			close(firstStarted)
			firstDone <- err
			return
		}
		defer tx.Rollback()

		if _, err := tx.Exec(`UPDATE pool_probe SET counter = counter + 1 WHERE id = 1`); err != nil {
			close(firstStarted)
			firstDone <- err
			return
		}
		close(firstStarted)

		time.Sleep(writeHoldTime)
		firstDone <- tx.Commit()
	}()

	<-firstStarted

	// The second writer starts once we know the first genuinely holds
	// SQLite's write lock, so its own write statement is guaranteed to
	// contend for that lock rather than racing to get there first.
	secondStart := time.Now()
	tx2, err := sqlDB.Begin()
	if err != nil {
		t.Fatalf("second Begin: %v", err)
	}
	_, err2 := tx2.Exec(`UPDATE pool_probe SET counter = counter + 1 WHERE id = 1`)
	secondElapsed := time.Since(secondStart)

	if err1 := <-firstDone; err1 != nil {
		t.Fatalf("first write transaction failed: %v", err1)
	}

	if err2 != nil {
		tx2.Rollback()
		t.Fatalf("second writer's Exec failed instead of blocking and retrying "+
			"(elapsed %s) -- busy_timeout does not appear to be taking effect: %v", secondElapsed, err2)
	}
	if err := tx2.Commit(); err != nil {
		t.Fatalf("second writer's Commit: %v", err)
	}

	// The second writer's Exec must have genuinely waited for the first
	// writer's write lock to free up (roughly writeHoldTime), not returned
	// immediately -- that's what distinguishes "serialized, thanks to
	// busy_timeout" from "got lucky/raced ahead".
	const minExpectedWait = writeHoldTime / 2
	if secondElapsed < minExpectedWait {
		t.Fatalf("second writer's Exec returned after only %s, expected at least %s "+
			"(the first writer held its transaction for %s) -- it may not have actually contended for the write lock",
			secondElapsed, minExpectedWait, writeHoldTime)
	}

	var counter int
	if err := sqlDB.QueryRow(`SELECT counter FROM pool_probe WHERE id = 1`).Scan(&counter); err != nil {
		t.Fatalf("reading final counter: %v", err)
	}
	if counter != 2 {
		t.Fatalf("expected both writers' increments to land (counter = 2), got %d -- a lost update", counter)
	}
	t.Logf("second writer waited %s for the first writer's %s-held transaction; both increments landed (counter=%d)",
		secondElapsed, writeHoldTime, counter)
}

// TestSameProcessCannotDisableWALViaMultipleOpens is a light sanity check
// that a second *sql.DB opened against the same file (as could happen if,
// say, a maintenance script also opened the vault's db.sqlite directly)
// still sees WAL mode -- confirming journal_mode really is persisted to the
// database file itself rather than being an artifact of the pragma having
// been set on one particular connection.
func TestSameProcessCannotDisableWALViaMultipleOpens(t *testing.T) {
	path := filepath.Join(t.TempDir(), "wal_persist_test.db")
	sqlDB1, err := sql.Open("sqlite", path+dsnPragmas)
	if err != nil {
		t.Fatalf("opening first handle: %v", err)
	}
	defer sqlDB1.Close()
	if err := migrations.Run(sqlDB1); err != nil {
		t.Fatalf("running migrations: %v", err)
	}

	// Opened with no DSN pragmas at all, to check what journal_mode a
	// completely unconfigured connection sees against the same file.
	sqlDB2, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatalf("opening second handle: %v", err)
	}
	defer sqlDB2.Close()

	var journalMode string
	if err := sqlDB2.QueryRow("PRAGMA journal_mode;").Scan(&journalMode); err != nil {
		t.Fatalf("checking journal mode: %v", err)
	}
	if journalMode != "wal" {
		t.Fatalf("expected the on-disk database to already be in WAL mode regardless of how it was opened, got %q", journalMode)
	}
}
