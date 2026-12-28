package main

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"log"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/alexedwards/scs/sqlite3store"
	"github.com/alexedwards/scs/v2"
	"github.com/joho/godotenv"
	_ "modernc.org/sqlite"

	"github.com/nate-griff/MMO-CPG/vault/internal/api"
	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/config"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/migrations"
	"github.com/nate-griff/MMO-CPG/vault/internal/reconcile"
	"github.com/nate-griff/MMO-CPG/vault/web"
	"github.com/nate-griff/MMO-CPG/vault/webadmin"
)

// dsnPragmas and maxOpenConns are named (rather than inlined below) so
// db_pool_test.go can build a test database against the exact same
// connection setup this process runs in, instead of a hand-copied string
// that could silently drift out of sync with production. See the DSN
// comment in main() for what each pragma is doing and why it has to be set
// this way rather than via a post-Open PRAGMA Exec.
//
// _txlock=immediate (issue #86): every BeginTx call in this process now
// executes "BEGIN IMMEDIATE" instead of a plain deferred "BEGIN". A deferred
// transaction pins a read snapshot at its *first statement*; if it later
// attempts a write and the database has changed since (from any commit
// anywhere, not necessarily something the write itself touches), the write
// fails immediately with SQLITE_BUSY/SQLITE_BUSY_SNAPSHOT -- busy_timeout
// does not retry that, because waiting longer cannot un-stale an
// already-pinned snapshot. Under the old SetMaxOpenConns(1) this was
// impossible (only one transaction could ever be in flight); under real
// concurrency it could hit any handler that reads before it writes inside
// one transaction, which is this codebase's standard pattern (see
// sdd/issue-80-report.md's follow-up section, and sdd/issue-86-report.md for
// this fix and its empirical verification). BEGIN IMMEDIATE instead acquires
// SQLite's write lock at BeginTx itself: a transaction is never in a
// read-then-upgrade state at all, so there is no snapshot to go stale. The
// tradeoff is that BeginTx can now itself block (subject to busy_timeout)
// waiting for a concurrent writer to finish, rather than only the first
// write statement blocking -- see main()'s DSN comment below and
// sdd/issue-86-report.md for what that changes about how a losing
// transaction observes a concurrent winner.
const (
	dsnPragmas   = "?_journal_mode=WAL&_busy_timeout=5000&_foreign_keys=on&_txlock=immediate"
	maxOpenConns = 10
)

// httpReadTimeout/httpWriteTimeout/httpIdleTimeout (issue #72 item 4) bound
// how long either *http.Server (playerServer/adminServer, below) will wait
// on a single connection at each phase of a request, so a client that never
// finishes sending a request or never reads its response can't tie up a
// server goroutine (and, indirectly, one of this process's maxOpenConns
// SQLite connections) forever.
//
// httpReadTimeout/httpWriteTimeout are set to the same 10s as
// VaultApiClient.REQUEST_TIMEOUT (adapters/minecraft/src/main/java/dev/
// nategriff/mmocpg/VaultApiClient.java) -- the mod's own budget for "this
// whole request/response round trip should have finished by now", chosen
// there against the same real, non-localhost, reverse-proxied deployment
// issue #46 found this vault actually runs behind (see that constant's
// javadoc). Matching it here means the server-side ceiling and the client's
// own patience run out at roughly the same time: a request the client has
// already given up on doesn't get to keep occupying a server-side
// connection/goroutine well past the point the mod stopped waiting for it,
// and a request within the client's own budget is never cut off early by a
// tighter server-side number picked independently of it.
//
// httpIdleTimeout is deliberately much more generous: it only bounds how
// long a keep-alive connection may sit open between requests (not an
// in-flight request itself), and this mod's own background pollers --
// WalletHud's 5s balance poll, CheckoutSessionKeeper's 60s heartbeat -- are
// exactly the kind of low-frequency, long-lived-connection traffic this
// value needs to not punish. A minute comfortably covers the 60s heartbeat
// cadence (so that poller's reused connection doesn't get dropped and force
// a fresh handshake on almost every heartbeat) while still eventually
// reclaiming a connection nothing is using any more.
const (
	httpReadTimeout  = 10 * time.Second
	httpWriteTimeout = 10 * time.Second
	httpIdleTimeout  = 60 * time.Second
)

// shutdownGracePeriod (issue #72 item 4) bounds how long graceful shutdown
// (see main()'s signal handling below) will wait for in-flight requests to
// finish before giving up and returning anyway. Set comfortably above
// httpReadTimeout/httpWriteTimeout (which themselves match the mod's own
// REQUEST_TIMEOUT) so a request that is merely slow -- not hung -- has room
// to complete normally during a deploy instead of being cut off by the
// shutdown path before its own timeout would have caught it; bounded rather
// than unbounded so a deploy can never hang indefinitely waiting on a
// connection that will genuinely never finish (a stuck client, a network
// partition).
const shutdownGracePeriod = 20 * time.Second

// deviceLinkSweepInterval (issue #72 item 3b) matches the existing abandon
// sweeper's 60s interval (see the `go reconcile.StartAbandonSweeper(...)`
// call below) -- there's no reason for these two background hygiene loops
// to run on different cadences, and reusing the existing interval keeps this
// change from introducing a second sweep-frequency knob to reason about for
// no real benefit: device_links rows carry a 10-minute expires_at TTL, so a
// 60s sweep interval reaps a stale row within, at worst, one minute of it
// becoming eligible -- more than tight enough for a background hygiene job
// with no user-facing latency requirement of its own.
const deviceLinkSweepInterval = 60 * time.Second

// newHTTPServer builds an *http.Server with this process's shared timeout
// policy. Both playerServer and adminServer are built through this one
// function rather than two separate struct literals, so the two listeners
// cannot silently drift out of sync on these values, and so server_test.go
// can assert on the constructed struct's fields directly without spinning up
// a real listener or driving main() itself.
func newHTTPServer(addr string, handler http.Handler, protocols *http.Protocols) *http.Server {
	return &http.Server{
		Addr:         addr,
		Handler:      handler,
		Protocols:    protocols,
		ReadTimeout:  httpReadTimeout,
		WriteTimeout: httpWriteTimeout,
		IdleTimeout:  httpIdleTimeout,
	}
}

// shutdowner is the subset of *http.Server's interface gracefulShutdown
// needs, narrowed so server_test.go can exercise the deadline-independence
// property below against lightweight fakes instead of real listeners.
type shutdowner interface {
	Shutdown(ctx context.Context) error
}

// gracefulShutdown shuts down playerServer and adminServer concurrently, each
// against its own freshly-started context.WithTimeout(ctx, timeout) budget
// (issue #103), instead of both sharing one sequential deadline.
//
// The old code called playerServer.Shutdown(shutdownCtx) followed by
// adminServer.Shutdown(shutdownCtx), both against a single
// context.WithTimeout(context.Background(), shutdownGracePeriod) created once
// up front. If the player server's drain used up the whole budget (a slow or
// stuck in-flight request), adminServer.Shutdown was only ever invoked once
// that shared context had already expired. net/http.Server.Shutdown's poll
// loop selects on ctx.Done() between checks for idle connections, so an
// already-expired context makes it return immediately -- dropping any of the
// admin server's still in-flight connections on the spot, without ever
// getting a chance to drain them, rather than the admin server getting a fair
// shutdownGracePeriod window of its own to do so.
//
// Running both shutdowns as concurrent goroutines, each starting its own
// timer, means neither server's drain time can eat into the other's budget:
// both get the full timeout, measured from when their own shutdown actually
// begins.
func gracefulShutdown(ctx context.Context, timeout time.Duration, playerServer, adminServer shutdowner) error {
	shutdownOne := func(name string, srv shutdowner) error {
		shutdownCtx, cancel := context.WithTimeout(ctx, timeout)
		defer cancel()
		if err := srv.Shutdown(shutdownCtx); err != nil {
			return fmt.Errorf("%s server shutdown: %w", name, err)
		}
		return nil
	}

	var wg sync.WaitGroup
	errs := make([]error, 2)
	wg.Add(2)
	go func() { defer wg.Done(); errs[0] = shutdownOne("player", playerServer) }()
	go func() { defer wg.Done(); errs[1] = shutdownOne("admin", adminServer) }()
	wg.Wait()

	return errors.Join(errs...)
}

func main() {
	if err := godotenv.Load(); err != nil && !errors.Is(err, os.ErrNotExist) {
		log.Fatalf("loading .env: %v", err)
	}

	cfg, err := config.Load()
	if err != nil {
		log.Fatalf("config: %v", err)
	}

	// journal_mode, busy_timeout and foreign_keys are all set via DSN query
	// parameters, not a one-off PRAGMA Exec after Open, because
	// modernc.org/sqlite applies query-parameter pragmas inside newConn --
	// i.e. on *every* physical connection the pool opens, present and future
	// -- whereas a plain sqlDB.Exec(...) only ever reaches whichever single
	// physical connection happens to service that call. That distinction was
	// harmless while SetMaxOpenConns(1) capped the pool at one physical
	// connection for the process's whole lifetime, but it matters a lot now
	// that the pool can hold several: busy_timeout and foreign_keys are
	// per-connection session settings in SQLite (they reset on every new
	// connection), so a one-off Exec would silently leave any
	// pool-opened-later connection at busy_timeout=0 and foreign_keys=OFF.
	// Confirmed empirically before making this change: opening 10 concurrent
	// physical connections against a DB configured via a post-Open Exec left
	// one of them reporting busy_timeout=0 despite the Exec having
	// "succeeded"; the DSN form applied busy_timeout, journal_mode and
	// foreign_keys identically across all 10. (journal_mode=WAL is actually
	// persisted to the database file itself rather than being per-connection,
	// so a one-off Exec happens to work for it alone -- but there's no reason
	// to special-case it when the DSN form is correct for all three and this
	// is the one place connection setup happens.)
	//
	// _txlock=immediate (issue #86, see the const block's comment above for
	// the mechanism it fixes) is not itself a PRAGMA -- it's a
	// modernc.org/sqlite driver default recorded per-connection from the DSN
	// (driver.go's own doc comment: "deferred" (the default), "immediate", or
	// "exclusive"), consulted when BeginTx executes "begin [mode]" as the
	// transaction's opening statement. There is no PRAGMA-style readback for
	// it the way journal_mode has below, so it can't be verified the same
	// way; being a DSN query parameter, applyQueryParams sets it identically
	// on every physical connection the pool ever opens (the same mechanism
	// that makes busy_timeout/foreign_keys safe above), so there's no
	// per-connection drift risk to check for in the first place. Confirmed
	// empirically (not just from the doc comment) that BeginTx genuinely
	// blocks, subject to busy_timeout, waiting for a concurrent write lock
	// holder -- see sdd/issue-86-report.md.
	dsn := cfg.DBPath + dsnPragmas
	sqlDB, err := sql.Open("sqlite", dsn)
	if err != nil {
		log.Fatalf("opening database: %v", err)
	}
	defer sqlDB.Close()
	// A small pool, not an unbounded one: SQLite's engine grants the write
	// lock to only one transaction at a time no matter how large the pool
	// is (see the abandon sweeper comment below), so a big pool buys nothing
	// for writes. What it buys is headroom for reads (WAL mode lets readers
	// proceed concurrently with an in-progress writer) and for the 60s
	// abandon sweeper's own transaction to not force every unrelated request
	// to queue behind it the way SetMaxOpenConns(1) used to. maxOpenConns is
	// enough concurrent readers for this vault's realistic load (a handful of
	// players' Shop/Wallet/Session calls landing at once) with room to spare,
	// without the wasted file handles/memory a large pool would carry for no
	// benefit SQLite can actually deliver.
	sqlDB.SetMaxOpenConns(maxOpenConns)

	// Read back journal_mode rather than trusting the DSN parameter blindly:
	// confirm the pragma actually took (see the DSN comment above -- this is
	// the "don't assume from documentation alone" check). This also happens
	// to run on the very first physical connection ever opened against the
	// database file, before migrations or any handler can open a second one
	// concurrently -- avoiding the one transient SQLITE_BUSY the empirical
	// check above hit when 10 goroutines raced to open the very first
	// connection to a brand-new WAL file at once.
	var journalMode string
	if err := sqlDB.QueryRow("PRAGMA journal_mode;").Scan(&journalMode); err != nil {
		log.Fatalf("checking journal mode: %v", err)
	}
	if journalMode != "wal" {
		log.Fatalf("expected WAL journal mode, got %q", journalMode)
	}

	if err := migrations.Run(sqlDB); err != nil {
		log.Fatalf("running migrations: %v", err)
	}

	queries := db.New(sqlDB)

	sessions := scs.New()
	sessions.Store = sqlite3store.New(sqlDB)
	sessions.Lifetime = 24 * time.Hour
	sessions.Cookie.HttpOnly = true
	sessions.Cookie.SameSite = http.SameSiteLaxMode
	// One SessionManager (and therefore one Cookie config) is shared by both
	// the player and admin listeners -- see Dependencies.AdminAuth's doc
	// comment in internal/api/router.go for why that's safe even though the
	// two now answer on different hostnames: cookies are host-scoped (no
	// Domain attribute is set below), so a browser keeps two entirely
	// separate cookies, one per hostname, even though both are looked up in
	// the same underlying session store.
	//
	// Secure requires BOTH cfg.BaseURL and cfg.AdminBaseURL to be "https://"
	// before marking the cookie Secure, not just cfg.BaseURL: this attribute
	// is global to the shared SessionManager, so if it were driven by
	// cfg.BaseURL alone, an operator serving the admin surface over plain
	// http (behind a proxy that only terminates TLS for the player-facing
	// hostname, say) would get a Secure cookie stamped onto an insecure
	// origin -- the browser would silently refuse to store or send it at
	// all, breaking admin login in a way that's easy to misdiagnose as an
	// OAuth bug rather than a cookie attribute mismatch.
	sessions.Cookie.Secure = strings.HasPrefix(cfg.BaseURL, "https://") && strings.HasPrefix(cfg.AdminBaseURL, "https://")

	oauthConfig := auth.NewDiscordOAuthConfig(cfg.DiscordClientID, cfg.DiscordClientSecret, cfg.BaseURL)
	authHandlers := auth.NewHandlers(oauthConfig, sessions, queries, sqlDB)

	// The admin surface gets its own Discord OAuth handlers, built from
	// cfg.AdminBaseURL rather than cfg.BaseURL. NewDiscordOAuthConfig bakes
	// the redirect URI in at construction time (baseURL + "/auth/discord/
	// callback"), so this can't be the same *auth.Handlers instance as the
	// player router's with the URL swapped in per-request -- it's a
	// genuinely separate oauth2.Config pointed at a different registered
	// Discord redirect URI (see RELEASING.md's self-hosting note on
	// registering it).
	adminOAuthConfig := auth.NewDiscordOAuthConfig(cfg.DiscordClientID, cfg.DiscordClientSecret, cfg.AdminBaseURL)
	adminAuthHandlers := auth.NewHandlers(adminOAuthConfig, sessions, queries, sqlDB)

	router := api.NewRouter(api.Dependencies{
		Auth:          authHandlers,
		Sessions:      sessions,
		Queries:       queries,
		DB:            sqlDB,
		StaticHandler: api.NewStaticHandler(web.FS),

		ClientIPHeader: cfg.ClientIPHeader,
	})
	if cfg.ClientIPHeader != "" {
		log.Printf("rate limiting by the %q request header; the player port must be reachable only through the proxy that sets it", cfg.ClientIPHeader)
	}

	adminRouter := api.NewAdminRouter(api.Dependencies{
		Sessions:           sessions,
		Queries:            queries,
		DB:                 sqlDB,
		AdminAllowlist:     cfg.AdminDiscordIDs,
		AdminAuth:          adminAuthHandlers,
		AdminStaticHandler: api.NewStaticHandler(webadmin.FS),
	})

	// The abandon sweeper shares sqlDB with both routers, but its atomicity
	// with respect to a concurrent heartbeat or reconcile does not come from
	// pool size (the pool holds several connections now, see SetMaxOpenConns
	// above). It comes from SQLite itself: the engine grants its write lock
	// to only one transaction at a time regardless of how many *sql.DB
	// connections exist -- true under the deferred locking this codebase used
	// to run under, and still true now that dsnPragmas' _txlock=immediate
	// (issue #86) makes every BeginTx acquire that lock upfront rather than
	// at its first write -- and sweepSession's writes run inside a single
	// transaction that re-checks the same staleness cutoff via a
	// compare-and-swap (MarkCheckoutSessionAbandoned / MarkCanonicalItemLocked)
	// rather than trusting the candidate list read outside that transaction --
	// see sweepSession's doc comment in internal/reconcile/abandon.go for the
	// full argument.
	sweepCtx, cancelSweep := context.WithCancel(context.Background())
	defer cancelSweep()
	// The never-heartbeat timeout (rc.2 stabilization B2) is an hour, not the
	// same 5 minutes as the heartbeat timeout: the dashboard is the only
	// place a checkout session is actually created in Phase 1, and it never
	// calls the heartbeat endpoint at all, so a session with no heartbeat yet
	// just means "checked out from the dashboard, game not launched yet" --
	// not "abandoned". An hour is on the same order as how long a player
	// might reasonably take between checking an item out on a phone or work
	// laptop and actually launching Minecraft; it is a judgment call (the
	// review left the exact number open), not a precisely-tuned constant --
	// see internal/reconcile/abandon.go's doc comment on SweepAbandonedSessions
	// for the full split-predicate rationale.
	go reconcile.StartAbandonSweeper(sweepCtx, sqlDB, queries, 60*time.Second, 5*time.Minute, time.Hour)
	// Shares sweepCtx with the abandon sweeper above (issue #72 item 3b): a
	// single signal-triggered cancellation (below) stops every background
	// hygiene loop this process runs, not just one of them. See
	// internal/reconcile/devicelink.go's doc comment for why this sweeper
	// doesn't need sqlDB the way the abandon sweeper does.
	go reconcile.StartDeviceLinkSweeper(sweepCtx, queries, deviceLinkSweepInterval)

	// Protocols opts into HTTP/2 over plain cleartext connections (h2c) on
	// top of the existing HTTP/1.1 support -- no TLS on this internal hop,
	// TLS terminates at an external reverse proxy by design. This is the
	// standard library's native h2c mechanism (Go 1.24+); it replaces the
	// older golang.org/x/net/http2/h2c.NewHandler wrapper approach, which is
	// now deprecated in favor of this. A connection that doesn't request
	// HTTP/2 is served as plain HTTP/1.1 exactly as before, so this is
	// strictly additive.
	h2cProtocols := new(http.Protocols)
	h2cProtocols.SetHTTP1(true)
	h2cProtocols.SetUnencryptedHTTP2(true)

	playerServer := newHTTPServer(":"+cfg.Port, router, h2cProtocols)
	adminServer := newHTTPServer(":"+cfg.AdminPort, adminRouter, h2cProtocols)

	// signalCtx (issue #72 item 4) is done as soon as this process receives
	// SIGINT or SIGTERM -- Ctrl+C locally, and the signal a process manager
	// (systemd, Docker, etc.) sends on a normal stop/restart before
	// escalating to SIGKILL, which is what makes this the right hook for a
	// graceful shutdown rather than something more MC-specific. stop() is
	// deferred so this process's own signal handler doesn't outlive main()
	// and so a second SIGINT/SIGTERM during shutdown reverts to the Go
	// runtime's default (immediate-exit) handling instead of being silently
	// absorbed by a handler that's already mid-shutdown.
	signalCtx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	errCh := make(chan error, 2)
	go func() {
		log.Printf("listening on :%s", cfg.Port)
		errCh <- playerServer.ListenAndServe()
	}()
	go func() {
		log.Printf("admin listening on :%s", cfg.AdminPort)
		errCh <- adminServer.ListenAndServe()
	}()

	// Wait for whichever comes first: a shutdown signal, or either server
	// exiting on its own (e.g. its port is already in use -- ListenAndServe
	// returns immediately in that case, before ever accepting a connection,
	// so there's nothing in flight for the graceful path below to wait on).
	//
	// unexpectedServerErr tracks which of those two happened, so this
	// process can still exit non-zero on a genuine startup/runtime failure
	// (e.g. a bind error) after attempting a graceful shutdown of whichever
	// server did come up -- preserving the exit-code contract the old
	// `log.Fatal(<-errCh)` gave any process manager watching this process,
	// while no longer dropping an in-flight request on that same failure
	// path the way an immediate log.Fatal would have.
	unexpectedServerErr := false
	select {
	case <-signalCtx.Done():
		log.Print("shutdown signal received, draining in-flight requests")
	case err := <-errCh:
		log.Printf("server exited unexpectedly: %v", err)
		unexpectedServerErr = true
	}

	// http.Server.Shutdown already does the right thing for in-flight
	// requests -- stop accepting new connections, wait for active ones to
	// finish (or for its own shutdownGracePeriod budget to expire, whichever
	// comes first) -- for both HTTP/1.1 and the h2c-upgraded HTTP/2
	// connections this process also serves, so nothing here has to hand-roll
	// that part. Both servers are shut down even if only one of them is what
	// actually triggered the errCh branch above: Shutdown on a server whose
	// ListenAndServe already returned (with or without ever successfully
	// binding) is documented as safe and effectively a no-op, so this
	// doesn't need to special-case which server (if either) is still
	// actually serving.
	//
	// gracefulShutdown (issue #103) runs both Shutdown calls concurrently,
	// each against its own context.WithTimeout(_, shutdownGracePeriod) --
	// not context.Background() directly, and not one shared context handed
	// to both sequentially -- see that function's doc comment for why a
	// shared sequential budget let a slow player-server drain leave the
	// admin server with an already-expired context.
	shutdownErr := gracefulShutdown(context.Background(), shutdownGracePeriod, playerServer, adminServer)
	// Stop the abandon/device-link sweepers only once both servers have
	// finished draining, not before: there's no hard dependency between an
	// in-flight request and either background loop, but shutting the
	// user-facing surface down first, then internal housekeeping, is the
	// more conservative order and costs nothing -- both sweepers already
	// tolerate ctx cancellation mid-tick cleanly (they simply don't run
	// again), so there's no reason to race this against Shutdown() instead.
	cancelSweep()

	if shutdownErr != nil {
		log.Printf("graceful shutdown encountered errors: %v", shutdownErr)
	}
	log.Print("shutdown complete")

	if unexpectedServerErr {
		os.Exit(1)
	}
}
