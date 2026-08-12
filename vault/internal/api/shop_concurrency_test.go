package api

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"
	"time"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// requestOutcome captures how one concurrent request into the router fared,
// including whether the test's own hard timeout (not Go's global test
// timeout) had to intervene.
type requestOutcome struct {
	name     string
	code     int
	body     string
	duration time.Duration
	timedOut bool
}

// runWithHardTimeout drives req through router in its own goroutine and
// races it against timeout. If the handler never returns, the outer
// goroutine (and in turn the caller) still unblocks after timeout -- the
// inner goroutine is abandoned (a goroutine leak in the test process, not a
// hang in the test itself). That is exactly what turns a genuine deadlock
// into a clear, fast test failure instead of a run that hangs until go
// test's own global timeout kills everything with a far less useful stack
// dump. See issue #42's brief, point 4.
func runWithHardTimeout(router http.Handler, name string, req *http.Request, timeout time.Duration) requestOutcome {
	start := time.Now()
	done := make(chan *httptest.ResponseRecorder, 1)
	go func() {
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, req)
		done <- rec
	}()
	select {
	case rec := <-done:
		return requestOutcome{name: name, code: rec.Code, body: rec.Body.String(), duration: time.Since(start)}
	case <-time.After(timeout):
		return requestOutcome{name: name, duration: time.Since(start), timedOut: true}
	}
}

func sellDirectRequestFor(cookie *http.Cookie) *http.Request {
	body, _ := json.Marshal(map[string]any{"nativeItemId": "minecraft:coal", "quantity": 1})
	req := httptest.NewRequest(http.MethodPost, "/api/shop/minecraft/sell-direct", bytes.NewReader(body))
	req.AddCookie(cookie)
	return req
}

func sellRequestFor(cookie *http.Cookie) *http.Request {
	body, _ := json.Marshal(map[string]any{"subcategory": "Coal", "quantity": 1})
	req := httptest.NewRequest(http.MethodPost, "/api/shop/minecraft/sell", bytes.NewReader(body))
	req.AddCookie(cookie)
	return req
}

func buyRequestFor(cookie *http.Cookie) *http.Request {
	body, _ := json.Marshal(map[string]any{"subcategory": "Coal", "quantity": 1})
	req := httptest.NewRequest(http.MethodPost, "/api/shop/minecraft/buy", bytes.NewReader(body))
	req.AddCookie(cookie)
	return req
}

func walletRequestFor(cookie *http.Cookie) *http.Request {
	req := httptest.NewRequest(http.MethodGet, "/api/players/me/wallet", nil)
	req.AddCookie(cookie)
	return req
}

// TestShopConcurrentSellBurstDoesNotWedgeSubsequentRequests reproduces issue
// #42's live-testing report empirically: a burst of "Sell inventory"
// sell-direct calls, fired as real overlapping goroutines rather than one at
// a time (matching the post-#41 reality that the render thread no longer
// serializes them tightly), interleaved with plain row Sell/Buy calls and a
// wallet read the way WalletHud's poll or a row click would land mid-burst
// in real play.
//
// Every request is wrapped in the test's own hard timeout
// (runWithHardTimeout) rather than relying on go test's global timeout, so a
// genuine vault-side deadlock fails this test fast and clearly instead of
// hanging the whole run. The final assertion drives one more plain Sell
// after the burst completes -- the exact symptom the issue reports (every
// subsequent Shop call failing with a client-side timeout after a burst).
func TestShopConcurrentSellBurstDoesNotWedgeSubsequentRequests(t *testing.T) {
	const (
		burstSize             = 40
		perRequestHardTimeout = 5 * time.Second
	)

	// newTestRouter's DB pool is configured with SetMaxOpenConns(1), same as
	// cmd/vault/main.go in production -- see router_test.go's comment on why
	// that isn't incidental for a concurrency test like this one.
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, cookie := newSellDirectPlayer(t, sessions, queries)

	// sell-direct needs neither a Stored item nor vault capacity (that's the
	// point of the endpoint), but the interleaved plain Sell/Buy calls do --
	// seeded here so they have something real to do rather than failing on
	// unrelated 400s that would mask a hang elsewhere.
	if _, err := queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 999}); err != nil {
		t.Fatalf("CreateVaultCapacity: %v", err)
	}
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-bulk-coal", player.ID, burstSize*2); err != nil {
		t.Fatalf("seeding stored coal: %v", err)
	}
	if _, err := sqlDB.Exec(`UPDATE wallets SET balance = 100000 WHERE player_id = ?`, player.ID); err != nil {
		t.Fatalf("seeding wallet balance: %v", err)
	}

	var (
		wg      sync.WaitGroup
		mu      sync.Mutex
		results []requestOutcome
	)
	record := func(o requestOutcome) {
		mu.Lock()
		results = append(results, o)
		mu.Unlock()
	}
	launch := func(name string, req *http.Request) {
		wg.Go(func() {
			record(runWithHardTimeout(router, name, req, perRequestHardTimeout))
		})
	}

	overallStart := time.Now()
	for i := range burstSize {
		launch(fmt.Sprintf("sell-direct-%02d", i), sellDirectRequestFor(cookie))
		// Interleave the unrelated calls partway through the burst -- not
		// before or after it -- the way a WalletHud poll or a row click
		// would land mid-burst in real play (brief point 3).
		switch i {
		case burstSize / 4:
			launch("wallet-read", walletRequestFor(cookie))
		case burstSize / 2:
			launch("plain-sell", sellRequestFor(cookie))
		case 3 * burstSize / 4:
			launch("plain-buy", buyRequestFor(cookie))
		}
	}

	// wg.Wait() itself has no timeout, but it doesn't need one: every
	// goroutine it is waiting on already raced its own request against
	// perRequestHardTimeout inside runWithHardTimeout and returned
	// regardless of whether the underlying router.ServeHTTP call ever came
	// back. So this can only block for roughly perRequestHardTimeout, not
	// indefinitely. The select below is a belt-and-suspenders safety net in
	// case something outside that per-request race is itself stuck.
	waitDone := make(chan struct{})
	go func() {
		wg.Wait()
		close(waitDone)
	}()
	select {
	case <-waitDone:
	case <-time.After(perRequestHardTimeout + 10*time.Second):
		t.Fatal("burst did not finish even after every request's own hard timeout should have unblocked it -- something outside runWithHardTimeout's per-request select is itself stuck")
	}
	overallElapsed := time.Since(overallStart)

	var (
		timedOut []string
		maxDur   time.Duration
		totalDur time.Duration
		non200s  []string
	)
	for _, r := range results {
		if r.timedOut {
			timedOut = append(timedOut, r.name)
			continue
		}
		totalDur += r.duration
		if r.duration > maxDur {
			maxDur = r.duration
		}
		if r.code != http.StatusOK {
			non200s = append(non200s, fmt.Sprintf("%s=%d(%s)", r.name, r.code, r.body))
		}
	}

	completed := len(results) - len(timedOut)
	if completed > 0 {
		t.Logf("burst of %d requests (%d sell-direct + 3 interleaved) finished in %s wall-clock; slowest single request %s; mean %s",
			len(results), burstSize, overallElapsed, maxDur, totalDur/time.Duration(completed))
	}
	if len(non200s) > 0 {
		t.Logf("non-200 responses (may be expected/incidental): %v", non200s)
	}

	if len(timedOut) > 0 {
		t.Fatalf("%d/%d requests needed the test's hard timeout to unstick -- genuine hang: %v", len(timedOut), len(results), timedOut)
	}

	if got, want := len(results), burstSize+3; got != want {
		t.Fatalf("expected %d recorded outcomes (%d burst + 3 interleaved), got %d", want, burstSize, got)
	}

	// The exact symptom from the live-testing report: every subsequent Shop
	// call after the burst -- including a plain row Sell -- failing with a
	// client-side timeout. Drive one more here, after the burst has fully
	// drained, and make sure it still completes promptly.
	postBurst := runWithHardTimeout(router, "post-burst-sell", sellRequestFor(cookie), perRequestHardTimeout)
	if postBurst.timedOut {
		t.Fatal("a plain Sell issued after the burst needed the hard timeout to unstick -- the vault is wedged post-burst, matching issue #42's report")
	}
	if postBurst.code != http.StatusOK {
		t.Fatalf("a plain Sell issued after the burst got an unexpected status %d", postBurst.code)
	}
}
