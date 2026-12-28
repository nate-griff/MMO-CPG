package main

import (
	"context"
	"errors"
	"net/http"
	"testing"
	"time"
)

// TestNewHTTPServerSetsConfiguredTimeouts pins the exact values chosen for
// issue #72 item 4: a plain assertion against the constructed *http.Server.
// (Graceful shutdown's own concurrency/deadline behavior is exercised
// separately below, by the TestGracefulShutdown* tests against gracefulShutdown.)
func TestNewHTTPServerSetsConfiguredTimeouts(t *testing.T) {
	protocols := new(http.Protocols)
	protocols.SetHTTP1(true)
	protocols.SetUnencryptedHTTP2(true)

	srv := newHTTPServer(":9999", http.NotFoundHandler(), protocols)

	if srv.ReadTimeout != httpReadTimeout {
		t.Errorf("ReadTimeout: expected %s, got %s", httpReadTimeout, srv.ReadTimeout)
	}
	if srv.WriteTimeout != httpWriteTimeout {
		t.Errorf("WriteTimeout: expected %s, got %s", httpWriteTimeout, srv.WriteTimeout)
	}
	if srv.IdleTimeout != httpIdleTimeout {
		t.Errorf("IdleTimeout: expected %s, got %s", httpIdleTimeout, srv.IdleTimeout)
	}
	if srv.Addr != ":9999" {
		t.Errorf("Addr: expected %q, got %q", ":9999", srv.Addr)
	}
	if srv.Protocols != protocols {
		t.Error("expected the passed-in Protocols value to be carried through unchanged (item 4's brief: don't touch the h2c/Protocols setup)")
	}
}

// TestNewHTTPServerBuildsIndependentServersForPlayerAndAdmin guards against
// the two listeners silently sharing more state than they should (e.g. one
// *http.Server value reused for both Addr values by mistake) -- main()
// calls newHTTPServer once per listener specifically so playerServer and
// adminServer can never drift apart on these fields, and this test pins
// that they are in fact two distinct values with their own Addr.
func TestNewHTTPServerBuildsIndependentServersForPlayerAndAdmin(t *testing.T) {
	protocols := new(http.Protocols)
	protocols.SetHTTP1(true)
	protocols.SetUnencryptedHTTP2(true)

	player := newHTTPServer(":8080", http.NotFoundHandler(), protocols)
	admin := newHTTPServer(":8081", http.NotFoundHandler(), protocols)

	if player == admin {
		t.Fatal("expected two distinct *http.Server values, got the same pointer")
	}
	if player.Addr == admin.Addr {
		t.Fatalf("expected different Addr values, both got %q", player.Addr)
	}
	if player.ReadTimeout != admin.ReadTimeout || player.WriteTimeout != admin.WriteTimeout || player.IdleTimeout != admin.IdleTimeout {
		t.Error("expected both servers to share the same timeout policy")
	}
}

// recordingShutdowner is a lightweight fake satisfying the shutdowner
// interface. Its Shutdown blocks until either finish is closed (simulating
// that server's in-flight work completing) or its ctx expires -- exactly
// net/http.Server.Shutdown's own contract of "wait for active connections to
// finish, or bail once ctx is done" -- and it records the wall-clock instant
// it was invoked so a test can compare when a pair of them actually started
// their own shutdown, without racing real listeners or real HTTP round trips.
type recordingShutdowner struct {
	finish  chan struct{}
	invoked chan time.Time
}

func newRecordingShutdowner() *recordingShutdowner {
	return &recordingShutdowner{
		finish:  make(chan struct{}),
		invoked: make(chan time.Time, 1),
	}
}

func (r *recordingShutdowner) Shutdown(ctx context.Context) error {
	r.invoked <- time.Now()
	select {
	case <-r.finish:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

// TestGracefulShutdownGivesEachServerItsOwnDeadline is the regression test for
// issue #103. Under the old code, playerServer.Shutdown(sharedCtx) was called
// to completion (or until sharedCtx expired) before adminServer.Shutdown
// (sharedCtx) was even invoked -- and because sharedCtx was a single
// context.WithTimeout created once up front, a player drain that consumed the
// whole budget meant adminServer.Shutdown only ever started once that shared
// deadline had already passed, dropping any admin-side in-flight connection
// instantly regardless of how little more time it actually needed.
//
// This drives gracefulShutdown with a player fake that never finishes (so its
// own shutdown call is guaranteed to run out its full timeout and fail) and
// an admin fake that finishes shortly after being invoked -- well within its
// own timeout, but only reachable at all if admin's shutdown began
// concurrently with player's rather than waiting for player's failure first.
func TestGracefulShutdownGivesEachServerItsOwnDeadline(t *testing.T) {
	const timeout = 60 * time.Millisecond

	player := newRecordingShutdowner()
	admin := newRecordingShutdowner()

	done := make(chan error, 1)
	go func() { done <- gracefulShutdown(context.Background(), timeout, player, admin) }()

	var playerInvokedAt, adminInvokedAt time.Time
	select {
	case playerInvokedAt = <-player.invoked:
	case <-time.After(time.Second):
		t.Fatal("player's Shutdown was never invoked")
	}
	select {
	case adminInvokedAt = <-admin.invoked:
	case <-time.After(time.Second):
		t.Fatal("admin's Shutdown was never invoked")
	}

	// The fix's whole point: both must start at essentially the same instant,
	// not one waiting on the other. A generous margin keeps this from being
	// sensitive to ordinary goroutine-scheduling noise while still easily
	// catching "sequential" behavior, which would separate these by roughly
	// the full timeout instead.
	if delta := adminInvokedAt.Sub(playerInvokedAt).Abs(); delta > 20*time.Millisecond {
		t.Fatalf("expected both servers' Shutdown to be invoked concurrently, got a %s gap (player=%v admin=%v)",
			delta, playerInvokedAt, adminInvokedAt)
	}

	// Let admin's own in-flight work finish well within its independent
	// timeout. Under the old sequential code this would never even be
	// reachable in time: admin's Shutdown wouldn't be called until after
	// player's own call gave up (at the full shared timeout), by which point
	// the shared context was already expired.
	close(admin.finish)
	// Player never finishes, so its own call must run out its full
	// independent timeout and fail -- this is expected and not what's under
	// test; what matters is that it does not affect admin's outcome.

	var err error
	select {
	case err = <-done:
	case <-time.After(time.Second):
		t.Fatal("gracefulShutdown did not return")
	}

	if err == nil {
		t.Fatal("expected an error from the player server's own exhausted timeout")
	}
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("expected the player failure to surface as context.DeadlineExceeded, got %v", err)
	}
	joined, ok := err.(interface{ Unwrap() []error })
	if !ok {
		t.Fatalf("expected an errors.Join result, got %T: %v", err, err)
	}
	errs := joined.Unwrap()
	if len(errs) != 1 {
		t.Fatalf("expected exactly one underlying error (player's; admin succeeded), got %d: %v", len(errs), errs)
	}
}

// TestGracefulShutdownSucceedsWhenBothServersDrainCleanly is the ordinary,
// uncontested case: both servers finish their in-flight work comfortably
// within their own timeout, so gracefulShutdown must report success.
func TestGracefulShutdownSucceedsWhenBothServersDrainCleanly(t *testing.T) {
	player := newRecordingShutdowner()
	admin := newRecordingShutdowner()
	close(player.finish)
	close(admin.finish)

	if err := gracefulShutdown(context.Background(), time.Second, player, admin); err != nil {
		t.Fatalf("expected a clean shutdown, got: %v", err)
	}
}

// TestGracefulShutdownJoinsErrorsFromBothServers confirms that when both
// servers fail to drain in time, both errors are preserved (via errors.Join)
// rather than only the first being reported -- matching the old code's
// errors.Join(shutdownErrs...) behavior, which this replaces.
func TestGracefulShutdownJoinsErrorsFromBothServers(t *testing.T) {
	player := newRecordingShutdowner()
	admin := newRecordingShutdowner()
	// Neither finish channel is ever closed, so both time out.

	err := gracefulShutdown(context.Background(), 20*time.Millisecond, player, admin)
	if err == nil {
		t.Fatal("expected both servers' exhausted timeouts to surface as errors")
	}
	joined, ok := err.(interface{ Unwrap() []error })
	if !ok {
		t.Fatalf("expected an errors.Join result, got %T: %v", err, err)
	}
	if errs := joined.Unwrap(); len(errs) != 2 {
		t.Fatalf("expected both servers' errors to be preserved, got %d: %v", len(errs), errs)
	}
}
