package reconcile

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"path/filepath"
	"testing"
	"time"

	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
)

// testDSNPragmas duplicates cmd/vault/main.go's dsnPragmas constant. It can't
// be imported directly -- main.go lives in package main, which nothing else
// can import -- so this is a deliberate, commented duplication, the same
// pattern vault/internal/api/sessions_concurrency_test.go and
// vault/cmd/vault/db_pool_test.go already use for the same reason. Keep it in
// sync with main.go's dsnPragmas if that ever changes.
//
// Should-fix #3: newTestQueries used to open with no DSN pragmas at all while
// its own comment claimed to mirror main.go's connection setup, silently
// leaving foreign_keys at SQLite's default of OFF. The load-bearing gap:
// checkout_sessions.player_id and canonical_items.owner_id are both
// `REFERENCES players(id)`, so a write with an unresolvable player id used to
// pass every test built on this harness and only fail live -- exactly the
// green-CI/broken-live gap issues #73 and #88 slipped through (see
// TestNewTestQueriesEnforcesForeignKeys below, which proves this harness now
// actually catches it).
const testDSNPragmas = "?_journal_mode=WAL&_busy_timeout=5000&_foreign_keys=on&_txlock=immediate"

// newTestQueries mirrors main.go's DSN pragmas (including foreign_keys=on,
// per Should-fix #3 above) and its SetMaxOpenConns(1) -- though for this
// package that limit is deliberate for a second, independent reason beyond
// mirroring production: with a single connection, any code path that used
// the non-transactional *db.Queries while a sweep transaction was open would
// deadlock rather than quietly work, so these tests exercise the same
// concurrency envelope the server actually runs in.
func newTestQueries(t *testing.T) (*db.Queries, *sql.DB) {
	t.Helper()
	sqlDB, err := sql.Open("sqlite", filepath.Join(t.TempDir(), "test.db")+testDSNPragmas)
	if err != nil {
		t.Fatalf("opening db: %v", err)
	}
	t.Cleanup(func() { sqlDB.Close() })
	sqlDB.SetMaxOpenConns(1)
	if err := migrations.Run(sqlDB); err != nil {
		t.Fatalf("running migrations: %v", err)
	}
	return db.New(sqlDB), sqlDB
}

// TestNewTestQueriesEnforcesForeignKeys is Should-fix #3, proven the same way
// main.go itself reads back journal_mode rather than trusting the DSN string
// blindly (see main()'s comment): don't just assert the pragma took from the
// DSN text, actually exercise it.
func TestNewTestQueriesEnforcesForeignKeys(t *testing.T) {
	_, sqlDB := newTestQueries(t)
	_, err := sqlDB.Exec(`INSERT INTO canonical_items
		(id, owner_id, category, subcategory, tier, stats_json, origin_game, origin_item_id, tags_json, vault_state)
		VALUES ('orphan-item', 'no-such-player', 'Weapon', 'Sword', 1, '{}', 'minecraft', 'minecraft:diamond_sword', '[]', 'Stored')`)
	if err == nil {
		t.Fatal("expected inserting a canonical_items row with a nonexistent owner_id to fail under foreign_keys=on, but it succeeded")
	}
}

// seedStaleSession creates one player, one Active checkout session last seen
// staleFor ago, and one CheckedOut item belonging to it.
//
// Timestamps are written in UTC because SQLite compares them as text against
// CURRENT_TIMESTAMP, which is always UTC (the same trap adapterlink.go
// documents for device_links.expires_at): a local-time seed would make these
// tests pass or fail depending on the host's timezone offset.
func seedStaleSession(t *testing.T, q *db.Queries, sqlDB *sql.DB, staleFor time.Duration) {
	t.Helper()
	player, err := q.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	itemIDs, err := json.Marshal([]string{"item-1"})
	if err != nil {
		t.Fatalf("marshalling item ids: %v", err)
	}
	staleTime := time.Now().UTC().Add(-staleFor)
	if _, err := sqlDB.Exec(
		`INSERT INTO checkout_sessions (id, player_id, game_id, item_ids_json, started_at, last_heartbeat_at, status) VALUES (?, ?, 'minecraft', ?, ?, ?, 'Active')`,
		"session-1", player.ID, string(itemIDs), staleTime, staleTime,
	); err != nil {
		t.Fatalf("seeding stale session: %v", err)
	}
	if _, err := sqlDB.Exec(
		`INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, material, stats_json, origin_game, origin_item_id, tags_json, vault_state, checked_out_to_game_id, checked_out_to_session_id) VALUES ('item-1', ?, 'Weapon', 'Sword', 7, 'Diamond', '{}', 'minecraft', 'minecraft:diamond_sword', '[]', 'CheckedOut', 'minecraft', 'session-1')`,
		player.ID,
	); err != nil {
		t.Fatalf("seeding checked-out item: %v", err)
	}
}

// seedStaleSessionSQLiteTimestampFormat creates the same fixture as
// seedStaleSession - one player, one Active checkout session, one CheckedOut
// item - except started_at/last_heartbeat_at are computed and formatted
// entirely by SQLite's own datetime() function, which renders as
// "YYYY-MM-DD HH:MM:SS": the exact text CURRENT_TIMESTAMP writes, and
// therefore the exact text the real Create/Heartbeat handlers in
// api/sessions.go write in production. seedStaleSession's timestamps, by
// contrast, come from a bound Go time.Time, whose driver-formatted text looks
// like "2026-08-04 05:27:53.4853223 +0000 UTC" - fractional seconds and a
// "+0000 UTC" suffix that CURRENT_TIMESTAMP never produces.
//
// Every other positive-sweep test in this file (asserting the sweep actually
// fires) seeds with the bound-time.Time format, so they only prove the
// cutoff comparison works against its own format. This helper backs the one
// test that proves it also works cross-format, against what production
// actually writes.
func seedStaleSessionSQLiteTimestampFormat(t *testing.T, q *db.Queries, sqlDB *sql.DB, staleFor time.Duration) {
	t.Helper()
	player, err := q.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	itemIDs, err := json.Marshal([]string{"item-1"})
	if err != nil {
		t.Fatalf("marshalling item ids: %v", err)
	}
	offset := fmt.Sprintf("-%d seconds", int(staleFor.Seconds()))
	if _, err := sqlDB.Exec(
		`INSERT INTO checkout_sessions (id, player_id, game_id, item_ids_json, started_at, last_heartbeat_at, status) VALUES (?, ?, 'minecraft', ?, datetime('now', ?), datetime('now', ?), 'Active')`,
		"session-1", player.ID, string(itemIDs), offset, offset,
	); err != nil {
		t.Fatalf("seeding stale session: %v", err)
	}
	if _, err := sqlDB.Exec(
		`INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, material, stats_json, origin_game, origin_item_id, tags_json, vault_state, checked_out_to_game_id, checked_out_to_session_id) VALUES ('item-1', ?, 'Weapon', 'Sword', 7, 'Diamond', '{}', 'minecraft', 'minecraft:diamond_sword', '[]', 'CheckedOut', 'minecraft', 'session-1')`,
		player.ID,
	); err != nil {
		t.Fatalf("seeding checked-out item: %v", err)
	}
}

func assertSessionStatus(t *testing.T, q *db.Queries, sessionID, want string) {
	t.Helper()
	session, err := q.GetCheckoutSessionByID(t.Context(), sessionID)
	if err != nil {
		t.Fatalf("GetCheckoutSessionByID: %v", err)
	}
	if session.Status != want {
		t.Errorf("session %s: expected status %q, got %q", sessionID, want, session.Status)
	}
}

func assertItemVaultState(t *testing.T, q *db.Queries, itemID, want string) {
	t.Helper()
	item, err := q.GetCanonicalItemByID(t.Context(), itemID)
	if err != nil {
		t.Fatalf("GetCanonicalItemByID: %v", err)
	}
	if item.VaultState != want {
		t.Errorf("item %s: expected vault_state %q, got %q", itemID, want, item.VaultState)
	}
}

// longRunning is a processStartedAt far enough in the past that Should-fix
// #1's restart grace period never applies. Tests exercising steady-state
// heartbeat/never-heartbeat behavior pass this so they mean exactly what they
// meant before that fix existed.
var longRunning = time.Now().UTC().Add(-24 * time.Hour)

func TestSweepFlipsStaleSessionAndLocksItems(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	seedStaleSession(t, q, sqlDB, 10*time.Minute)

	count, err := SweepAbandonedSessions(t.Context(), sqlDB, q, longRunning, 5*time.Minute, time.Hour)
	if err != nil {
		t.Fatalf("SweepAbandonedSessions: %v", err)
	}
	if count != 1 {
		t.Errorf("expected 1 session swept, got %d", count)
	}
	assertSessionStatus(t, q, "session-1", "Abandoned")
	assertItemVaultState(t, q, "item-1", "Locked")
}

// TestSweepFlipsStaleSessionSeededInSQLiteTimestampFormat is the cross-format
// counterpart to TestSweepFlipsStaleSessionAndLocksItems above. The sweep's
// cutoff (time.Now().UTC().Add(-timeout), a bound Go time.Time) is compared
// as SQLite text against started_at/last_heartbeat_at values that SQLite
// itself formatted via datetime('now', ...) - the same "YYYY-MM-DD HH:MM:SS"
// shape CURRENT_TIMESTAMP produces in production. If cross-format text
// comparison ever silently evaluated false (e.g. a future
// _time_integer_format DSN change), every other positive-sweep test in this
// file would keep passing because they seed and compare within the same
// bound-time.Time format; only this test would catch the sweeper going
// silent.
func TestSweepFlipsStaleSessionSeededInSQLiteTimestampFormat(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	seedStaleSessionSQLiteTimestampFormat(t, q, sqlDB, 10*time.Minute)

	count, err := SweepAbandonedSessions(t.Context(), sqlDB, q, longRunning, 5*time.Minute, time.Hour)
	if err != nil {
		t.Fatalf("SweepAbandonedSessions: %v", err)
	}
	if count != 1 {
		t.Errorf("expected 1 session swept, got %d", count)
	}
	assertSessionStatus(t, q, "session-1", "Abandoned")
	assertItemVaultState(t, q, "item-1", "Locked")
}

func TestSweepIgnoresRecentSessionWithNoHeartbeatYet(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	player, err := q.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	itemIDs, _ := json.Marshal([]string{"item-1"})
	if _, err := sqlDB.Exec(
		`INSERT INTO checkout_sessions (id, player_id, game_id, item_ids_json, status) VALUES (?, ?, 'minecraft', ?, 'Active')`,
		"session-1", player.ID, string(itemIDs),
	); err != nil {
		t.Fatalf("seeding fresh session: %v", err)
	}

	count, err := SweepAbandonedSessions(t.Context(), sqlDB, q, longRunning, 5*time.Minute, time.Hour)
	if err != nil {
		t.Fatalf("SweepAbandonedSessions: %v", err)
	}
	if count != 0 {
		t.Errorf("expected 0 sessions swept (too recent), got %d", count)
	}
	assertSessionStatus(t, q, "session-1", "Active")
}

// TestSweepIgnoresAlreadyReconciledSession covers the outer filter: a session
// the mod closed cleanly is not a candidate at all, however long ago it ran.
func TestSweepIgnoresAlreadyReconciledSession(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	seedStaleSession(t, q, sqlDB, 10*time.Minute)
	if _, err := sqlDB.Exec(
		`UPDATE checkout_sessions SET status = 'Reconciled', ended_at = CURRENT_TIMESTAMP WHERE id = 'session-1'`,
	); err != nil {
		t.Fatalf("closing session: %v", err)
	}
	if _, err := sqlDB.Exec(
		`UPDATE canonical_items SET vault_state = 'Stored', checked_out_to_game_id = NULL, checked_out_to_session_id = NULL WHERE id = 'item-1'`,
	); err != nil {
		t.Fatalf("returning item: %v", err)
	}

	count, err := SweepAbandonedSessions(t.Context(), sqlDB, q, longRunning, 5*time.Minute, time.Hour)
	if err != nil {
		t.Fatalf("SweepAbandonedSessions: %v", err)
	}
	if count != 0 {
		t.Errorf("expected 0 sessions swept, got %d", count)
	}
	assertItemVaultState(t, q, "item-1", "Stored")
}

// TestSweepSessionAbortsWhenReconciledAfterCandidateRead is the race-condition
// regression test.
//
// SweepAbandonedSessions reads its candidate list outside any transaction, so
// in the running server a legitimate late Reconcile from the mod can land
// between that read and the sweep's writes. This test reproduces exactly that
// interleaving deterministically: it performs the candidate read itself,
// proves the session was selected, then applies the state a concurrent
// Reconcile would have applied, and only then runs the write half of the sweep
// (sweepSession) carrying the now-stale decision from the earlier read.
//
// Without the compare-and-swap in MarkCheckoutSessionAbandoned /
// MarkCanonicalItemLocked, the sweep would drag the freshly-Stored item back to
// Locked and the freshly-Reconciled session back to Abandoned - stranding an
// item the player legitimately owns, with no admin unlock tooling in Phase 1.
func TestSweepSessionAbortsWhenReconciledAfterCandidateRead(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	seedStaleSession(t, q, sqlDB, 10*time.Minute)

	heartbeatCutoff := time.Now().UTC().Add(-5 * time.Minute)
	neverHeartbeatCutoff := time.Now().UTC().Add(-time.Hour)
	candidates, err := q.ListStaleActiveSessions(t.Context(), db.ListStaleActiveSessionsParams{
		HeartbeatCutoff: sql.NullTime{Time: heartbeatCutoff, Valid: true}, NeverHeartbeatCutoff: neverHeartbeatCutoff,
	})
	if err != nil {
		t.Fatalf("ListStaleActiveSessions: %v", err)
	}
	if len(candidates) != 1 {
		t.Fatalf("expected the stale session to be a sweep candidate, got %d candidates", len(candidates))
	}

	// The interleaved Reconcile: item comes home Stored, session closes.
	if _, err := sqlDB.Exec(
		`UPDATE canonical_items SET vault_state = 'Stored', checked_out_to_game_id = NULL, checked_out_to_session_id = NULL WHERE id = 'item-1'`,
	); err != nil {
		t.Fatalf("simulating concurrent reconcile (item): %v", err)
	}
	if _, err := sqlDB.Exec(
		`UPDATE checkout_sessions SET status = 'Reconciled', ended_at = CURRENT_TIMESTAMP WHERE id = 'session-1'`,
	); err != nil {
		t.Fatalf("simulating concurrent reconcile (session): %v", err)
	}

	flipped, err := sweepSession(t.Context(), sqlDB, q, "session-1", heartbeatCutoff, neverHeartbeatCutoff)
	if err != nil {
		t.Fatalf("sweepSession must abort cleanly on a lost race, got error: %v", err)
	}
	if flipped {
		t.Error("expected the sweep to skip a session reconciled after the candidate read")
	}
	assertSessionStatus(t, q, "session-1", "Reconciled")
	assertItemVaultState(t, q, "item-1", "Stored")
}

// TestSweepSessionAbortsWhenHeartbeatArrivesAfterCandidateRead is the other
// half of the race, and the one a status-only compare-and-swap would miss: a
// late heartbeat leaves the session 'Active', so only re-checking the
// staleness predicate itself can tell that the mod is demonstrably alive and
// this session must not be abandoned out from under a live game.
func TestSweepSessionAbortsWhenHeartbeatArrivesAfterCandidateRead(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	seedStaleSession(t, q, sqlDB, 10*time.Minute)

	heartbeatCutoff := time.Now().UTC().Add(-5 * time.Minute)
	neverHeartbeatCutoff := time.Now().UTC().Add(-time.Hour)
	candidates, err := q.ListStaleActiveSessions(t.Context(), db.ListStaleActiveSessionsParams{
		HeartbeatCutoff: sql.NullTime{Time: heartbeatCutoff, Valid: true}, NeverHeartbeatCutoff: neverHeartbeatCutoff,
	})
	if err != nil {
		t.Fatalf("ListStaleActiveSessions: %v", err)
	}
	if len(candidates) != 1 {
		t.Fatalf("expected the stale session to be a sweep candidate, got %d candidates", len(candidates))
	}

	// The interleaved Heartbeat, written exactly as
	// UpdateCheckoutSessionHeartbeat writes it.
	if err := q.UpdateCheckoutSessionHeartbeat(t.Context(), "session-1"); err != nil {
		t.Fatalf("simulating concurrent heartbeat: %v", err)
	}

	flipped, err := sweepSession(t.Context(), sqlDB, q, "session-1", heartbeatCutoff, neverHeartbeatCutoff)
	if err != nil {
		t.Fatalf("sweepSession must abort cleanly on a lost race, got error: %v", err)
	}
	if flipped {
		t.Error("expected the sweep to skip a session that heartbeat after the candidate read")
	}
	assertSessionStatus(t, q, "session-1", "Active")
	assertItemVaultState(t, q, "item-1", "CheckedOut")
}

// TestStartAbandonSweeperRunsOnIntervalAndStopsOnCancel exercises the sweeper
// as main.go actually runs it: a real background goroutine, ticking against
// the same single-connection database another goroutine (here, the test) is
// reading from. It also pins the shutdown contract - the loop must return when
// its context is cancelled rather than outliving the process's shutdown.
func TestStartAbandonSweeperRunsOnIntervalAndStopsOnCancel(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	seedStaleSession(t, q, sqlDB, 10*time.Minute)

	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	stopped := make(chan struct{})
	go func() {
		defer close(stopped)
		StartAbandonSweeper(ctx, sqlDB, q, 10*time.Millisecond, 5*time.Minute, time.Hour)
	}()

	deadline := time.Now().Add(10 * time.Second)
	for {
		session, err := q.GetCheckoutSessionByID(ctx, "session-1")
		if err != nil {
			t.Fatalf("GetCheckoutSessionByID: %v", err)
		}
		if session.Status == "Abandoned" {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("sweeper never abandoned the stale session (status %q)", session.Status)
		}
		time.Sleep(10 * time.Millisecond)
	}
	assertItemVaultState(t, q, "item-1", "Locked")

	cancel()
	select {
	case <-stopped:
	case <-time.After(10 * time.Second):
		t.Fatal("sweeper did not return after its context was cancelled")
	}
}

// TestMarkCanonicalItemLockedRequiresCheckedOut pins the item-level guard on
// its own, at the query level: even handed an id, the write cannot pull a row
// that is not currently live in a game into Locked.
func TestMarkCanonicalItemLockedRequiresCheckedOut(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	seedStaleSession(t, q, sqlDB, 10*time.Minute)
	if _, err := sqlDB.Exec(`UPDATE canonical_items SET vault_state = 'Stored' WHERE id = 'item-1'`); err != nil {
		t.Fatalf("returning item: %v", err)
	}

	if _, err := q.MarkCanonicalItemLocked(t.Context(), "item-1"); !errors.Is(err, sql.ErrNoRows) {
		t.Fatalf("expected sql.ErrNoRows for an item that is not CheckedOut, got %v", err)
	}
	assertItemVaultState(t, q, "item-1", "Stored")
}

// seedNeverHeartbeatedSession creates one player, one Active checkout session
// that started startedAgo ago and has never received a heartbeat
// (last_heartbeat_at NULL - exactly what a dashboard-only checkout looks
// like, since dashboard/src/ never calls the heartbeat endpoint), and one
// CheckedOut item belonging to it.
func seedNeverHeartbeatedSession(t *testing.T, q *db.Queries, sqlDB *sql.DB, startedAgo time.Duration) {
	t.Helper()
	player, err := q.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	itemIDs, err := json.Marshal([]string{"item-1"})
	if err != nil {
		t.Fatalf("marshalling item ids: %v", err)
	}
	startedAt := time.Now().UTC().Add(-startedAgo)
	if _, err := sqlDB.Exec(
		`INSERT INTO checkout_sessions (id, player_id, game_id, item_ids_json, started_at, last_heartbeat_at, status) VALUES (?, ?, 'minecraft', ?, ?, NULL, 'Active')`,
		"session-1", player.ID, string(itemIDs), startedAt,
	); err != nil {
		t.Fatalf("seeding never-heartbeated session: %v", err)
	}
	if _, err := sqlDB.Exec(
		`INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, material, stats_json, origin_game, origin_item_id, tags_json, vault_state, checked_out_to_game_id, checked_out_to_session_id) VALUES ('item-1', ?, 'Weapon', 'Sword', 7, 'Diamond', '{}', 'minecraft', 'minecraft:diamond_sword', '[]', 'CheckedOut', 'minecraft', 'session-1')`,
		player.ID,
	); err != nil {
		t.Fatalf("seeding checked-out item: %v", err)
	}
}

// TestSweepIgnoresNeverHeartbeatedSessionPast5Minutes is B2's core regression
// test. A dashboard-only checkout (phone, work laptop, game not running yet)
// never heartbeats at all - dashboard/src/api.ts has no heartbeat call. Before
// the fix, ListStaleActiveSessions/MarkCheckoutSessionAbandoned treated
// "last_heartbeat_at IS NULL" as equivalent to "last_heartbeat_at < cutoff",
// so this session would be abandoned and its item permanently Locked (no
// admin-unlock tooling in Phase 1) just 5 minutes after a perfectly normal
// checkout, before the player even launched the game.
func TestSweepIgnoresNeverHeartbeatedSessionPast5Minutes(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	seedNeverHeartbeatedSession(t, q, sqlDB, 10*time.Minute)

	count, err := SweepAbandonedSessions(t.Context(), sqlDB, q, longRunning, 5*time.Minute, time.Hour)
	if err != nil {
		t.Fatalf("SweepAbandonedSessions: %v", err)
	}
	if count != 0 {
		t.Errorf("expected 0 sessions swept (never heartbeated, within the long grace window), got %d", count)
	}
	assertSessionStatus(t, q, "session-1", "Active")
	assertItemVaultState(t, q, "item-1", "CheckedOut")
}

// TestSweepReturnsNeverHeartbeatedSessionToStoredAfterLongWindow is B2's other
// half: a never-heartbeated session is eventually judged abandoned once
// started_at clears the much longer never-heartbeat window, but because it
// never handed anything to a live game (no heartbeat ever arrived to prove
// otherwise), its items come home to Stored rather than being stranded
// Locked.
func TestSweepReturnsNeverHeartbeatedSessionToStoredAfterLongWindow(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	seedNeverHeartbeatedSession(t, q, sqlDB, 2*time.Hour)

	count, err := SweepAbandonedSessions(t.Context(), sqlDB, q, longRunning, 5*time.Minute, time.Hour)
	if err != nil {
		t.Fatalf("SweepAbandonedSessions: %v", err)
	}
	if count != 1 {
		t.Errorf("expected 1 session swept, got %d", count)
	}
	assertSessionStatus(t, q, "session-1", "Abandoned")
	assertItemVaultState(t, q, "item-1", "Stored")

	item, err := q.GetCanonicalItemByID(t.Context(), "item-1")
	if err != nil {
		t.Fatalf("GetCanonicalItemByID: %v", err)
	}
	if item.CheckedOutToGameID.Valid || item.CheckedOutToSessionID.Valid {
		t.Errorf("expected checked-out pointers cleared, got game=%v session=%v", item.CheckedOutToGameID, item.CheckedOutToSessionID)
	}
}

// TestSweepProtectsLiveSessionDuringRestartGracePeriod is Should-fix #1's
// regression test. seedStaleSession-style fixtures always set started_at ==
// last_heartbeat_at, so this seeds its own fixture with an explicit
// last_heartbeat_at just past the 5-minute heartbeat timeout - reproducing a
// session that was heartbeating fine until a ~5-minute vault outage
// swallowed its last few heartbeat attempts. processStartedAt is set to 30
// seconds ago, simulating the sweeper's first tick (60s after main.go starts
// it) right after the vault came back from that outage. Without the grace
// period, cutoff = now-5min would already be past this session's last
// heartbeat and it would be wrongly Locked before it gets a chance to prove
// itself alive with a fresh heartbeat to the now-live vault.
func TestSweepProtectsLiveSessionDuringRestartGracePeriod(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	player, err := q.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	itemIDs, _ := json.Marshal([]string{"item-1"})
	startedAt := time.Now().UTC().Add(-1 * time.Hour)
	lastHeartbeat := time.Now().UTC().Add(-(5*time.Minute + time.Second))
	if _, err := sqlDB.Exec(
		`INSERT INTO checkout_sessions (id, player_id, game_id, item_ids_json, started_at, last_heartbeat_at, status) VALUES (?, ?, 'minecraft', ?, ?, ?, 'Active')`,
		"session-1", player.ID, string(itemIDs), startedAt, lastHeartbeat,
	); err != nil {
		t.Fatalf("seeding session: %v", err)
	}
	if _, err := sqlDB.Exec(
		`INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, material, stats_json, origin_game, origin_item_id, tags_json, vault_state, checked_out_to_game_id, checked_out_to_session_id) VALUES ('item-1', ?, 'Weapon', 'Sword', 7, 'Diamond', '{}', 'minecraft', 'minecraft:diamond_sword', '[]', 'CheckedOut', 'minecraft', 'session-1')`,
		player.ID,
	); err != nil {
		t.Fatalf("seeding checked-out item: %v", err)
	}

	processStartedAt := time.Now().UTC().Add(-30 * time.Second)
	count, err := SweepAbandonedSessions(t.Context(), sqlDB, q, processStartedAt, 5*time.Minute, time.Hour)
	if err != nil {
		t.Fatalf("SweepAbandonedSessions: %v", err)
	}
	if count != 0 {
		t.Errorf("expected 0 sessions swept (protected by restart grace period), got %d", count)
	}
	assertSessionStatus(t, q, "session-1", "Active")
	assertItemVaultState(t, q, "item-1", "CheckedOut")
}

// TestSweepFlipsGenuinelyStaleSessionOnceGraceHasElapsed is the counterpart to
// TestSweepProtectsLiveSessionDuringRestartGracePeriod: the exact same fixture
// (last heartbeat just past 5 minutes stale), but with a processStartedAt far
// in the past. This proves the restart-grace fix does not change behavior for
// the already-covered case - a session that genuinely went quiet for 5+
// minutes on a long-running process must still be swept exactly as before.
func TestSweepFlipsGenuinelyStaleSessionOnceGraceHasElapsed(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	player, err := q.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	itemIDs, _ := json.Marshal([]string{"item-1"})
	startedAt := time.Now().UTC().Add(-1 * time.Hour)
	lastHeartbeat := time.Now().UTC().Add(-(5*time.Minute + time.Second))
	if _, err := sqlDB.Exec(
		`INSERT INTO checkout_sessions (id, player_id, game_id, item_ids_json, started_at, last_heartbeat_at, status) VALUES (?, ?, 'minecraft', ?, ?, ?, 'Active')`,
		"session-1", player.ID, string(itemIDs), startedAt, lastHeartbeat,
	); err != nil {
		t.Fatalf("seeding session: %v", err)
	}
	if _, err := sqlDB.Exec(
		`INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, material, stats_json, origin_game, origin_item_id, tags_json, vault_state, checked_out_to_game_id, checked_out_to_session_id) VALUES ('item-1', ?, 'Weapon', 'Sword', 7, 'Diamond', '{}', 'minecraft', 'minecraft:diamond_sword', '[]', 'CheckedOut', 'minecraft', 'session-1')`,
		player.ID,
	); err != nil {
		t.Fatalf("seeding checked-out item: %v", err)
	}

	count, err := SweepAbandonedSessions(t.Context(), sqlDB, q, longRunning, 5*time.Minute, time.Hour)
	if err != nil {
		t.Fatalf("SweepAbandonedSessions: %v", err)
	}
	if count != 1 {
		t.Errorf("expected 1 session swept, got %d", count)
	}
	assertSessionStatus(t, q, "session-1", "Abandoned")
	assertItemVaultState(t, q, "item-1", "Locked")
}

// TestSweepJudgesNeverHeartbeatedSessionByPlainClockNotProcessStart is a
// regression test for a review finding on this same fix: graceAdjustedCutoff
// (Should-fix #1) must NOT be applied to neverHeartbeatCutoff (B2). The
// restart-ambiguity Should-fix #1 protects against only exists for the
// heartbeat branch - heartbeats stop arriving at the vault during an outage
// regardless of whether the client is fine, so that silence is evidence
// gathered *by this process* that a restart can invalidate. started_at is not
// evidence gathered by this process at all; it is a fact about the real world
// (when the dashboard checkout happened) that a vault restart has no bearing
// on. Clamping neverHeartbeatCutoff to processStartedAt the same way would
// only ever stretch B2's window with no safety benefit.
//
// Concretely: processStartedAt is 30 minutes ago (so, under the mistaken
// shared-clamp this test guards against, graceAdjustedCutoff would still be
// inside its grace window for a 1-hour neverHeartbeatTimeout, pinning
// neverHeartbeatCutoff at processStartedAt-1hr = 90 minutes ago instead of
// the plain now-1hr = 60 minutes ago). The session's started_at is 75 minutes
// ago: genuinely past the 1-hour never-heartbeat window (75 > 60), so it must
// be swept under the correct plain-clock rule, but the buggy shared-clamp
// would have computed a 90-minute cutoff and wrongly left it untouched
// (75 < 90) for another 15 minutes beyond its specified B2 window.
func TestSweepJudgesNeverHeartbeatedSessionByPlainClockNotProcessStart(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	seedNeverHeartbeatedSession(t, q, sqlDB, 75*time.Minute)

	processStartedAt := time.Now().UTC().Add(-30 * time.Minute)
	count, err := SweepAbandonedSessions(t.Context(), sqlDB, q, processStartedAt, 5*time.Minute, time.Hour)
	if err != nil {
		t.Fatalf("SweepAbandonedSessions: %v", err)
	}
	if count != 1 {
		t.Errorf("expected 1 session swept (started_at 75min ago is past the plain 1hr never-heartbeat window), got %d", count)
	}
	assertSessionStatus(t, q, "session-1", "Abandoned")
	assertItemVaultState(t, q, "item-1", "Stored")
}

// TestSweepLocksClaimedSilentSession: a client that claimed a session and then
// went quiet may have handed the items out, so they must be Locked, not
// returned - even though the claim was the only sign of life it ever sent.
func TestSweepLocksClaimedSilentSession(t *testing.T) {
	q, sqlDB := newTestQueries(t)
	seedNeverHeartbeatedSession(t, q, sqlDB, 2*time.Hour)
	if _, err := q.ClaimCheckoutSession(t.Context(), db.ClaimCheckoutSessionParams{
		ClaimID: sql.NullString{String: "client-a", Valid: true}, ID: "session-1", PlayerID: "player-1",
	}); err != nil {
		t.Fatalf("ClaimCheckoutSession: %v", err)
	}

	// Freshly claimed: left alone, although it started over an hour ago.
	if count, err := SweepAbandonedSessions(t.Context(), sqlDB, q, longRunning, 5*time.Minute, time.Hour); err != nil || count != 0 {
		t.Fatalf("sweeping a just-claimed session: count=%d err=%v, want 0, nil", count, err)
	}
	if _, err := sqlDB.Exec(`UPDATE checkout_sessions SET last_heartbeat_at = datetime('now', '-10 minutes') WHERE id = 'session-1'`); err != nil {
		t.Fatalf("ageing the claim: %v", err)
	}
	if count, err := SweepAbandonedSessions(t.Context(), sqlDB, q, longRunning, 5*time.Minute, time.Hour); err != nil || count != 1 {
		t.Fatalf("sweeping a silent claimed session: count=%d err=%v, want 1, nil", count, err)
	}
	assertSessionStatus(t, q, "session-1", "Abandoned")
	assertItemVaultState(t, q, "item-1", "Locked")
}
