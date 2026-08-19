package main

import (
	"context"
	"database/sql"
	"errors"
	"log"
	"net/http"
	"os"
	"strings"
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
	})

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
	go reconcile.StartAbandonSweeper(sweepCtx, sqlDB, queries, 60*time.Second, 5*time.Minute)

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

	playerServer := &http.Server{Addr: ":" + cfg.Port, Handler: router, Protocols: h2cProtocols}
	adminServer := &http.Server{Addr: ":" + cfg.AdminPort, Handler: adminRouter, Protocols: h2cProtocols}

	errCh := make(chan error, 2)
	go func() {
		log.Printf("listening on :%s", cfg.Port)
		errCh <- playerServer.ListenAndServe()
	}()
	go func() {
		log.Printf("admin listening on :%s", cfg.AdminPort)
		errCh <- adminServer.ListenAndServe()
	}()
	log.Fatal(<-errCh)
}
