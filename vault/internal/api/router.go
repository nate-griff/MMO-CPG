package api

import (
	"database/sql"
	"net/http"
	"strings"
	"time"

	"github.com/alexedwards/scs/v2"
	"github.com/go-chi/chi/v5"
	"golang.org/x/time/rate"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// startLinkRateLimit and startLinkRateBurst bound POST /api/adapter/link/start,
// the only unauthenticated route that writes a new row (device_links) for
// every call -- see ratelimit.go and adapterlink.go's Start handler. A real
// player links a device once per install and rarely again, so this budget
// only has to be generous enough to absorb a handful of legitimate retries
// in quick succession (a misclick, closing and reopening the linking
// screen), not sustained traffic: burst 5 covers that comfortably, and the
// 1-every-10-seconds sustained rate after the burst is exhausted still lets
// a single IP create up to ~360 rows/hour if it kept hammering the route
// forever, which is a small, bounded number rather than the unbounded one
// this task exists to close off -- and item 3b's reaper (see
// internal/reconcile/devicelink.go) means even a sustained abuse run at that
// capped rate never accumulates unboundedly in the table either, since every
// row it creates expires and gets swept within its 10-minute TTL plus one
// sweep interval.
var startLinkRateLimit = rate.Every(10 * time.Second) // 1 request per 10s, sustained

const startLinkRateBurst = 5

// maxRequestBodyBytes caps the size of every request body this router will
// read, on every route -- issue #110's fix for the fact that nothing in this
// package previously bounded body size at all, so a hostile or buggy client
// could make any handler's json.NewDecoder(r.Body).Decode buffer an
// arbitrarily large body into memory before ever getting to per-field
// validation. 1 MiB is sized against the single largest legitimate body this
// API accepts, ItemsImportHandler.Import's batch payload (see
// itemsimport.go's own maxImportItems for the companion per-request
// item-count cap): even a full maxImportItems-item batch, each item carrying
// a native id, quantity, durability pair, and a handful of enchantments,
// comes to a few tens of KB of JSON, so 1 MiB leaves roughly two orders of
// magnitude of headroom above that real worst case while still keeping the
// absolute worst case (an attacker just streaming bytes at this endpoint)
// cheap to detect and reject rather than unbounded.
const maxRequestBodyBytes int64 = 1 << 20 // 1 MiB

// limitRequestBody wraps r.Body in http.MaxBytesReader so any attempt to read
// past limit fails with a clear error instead of silently buffering an
// arbitrarily large body. It's applied once, globally, in NewRouter (and
// NewAdminRouter) rather than ad hoc inside individual handlers, so it's
// enforced before any handler's own json.NewDecoder ever starts reading, and
// every current and future POST handler in this package gets it for free
// without remembering to opt in. Every decode-error branch in this package
// already treats a failed Decode as a plain 400 "invalid request body" (see
// e.g. itemsimport.go's Import), which is exactly the error json.Decode
// surfaces once the underlying MaxBytesReader trips -- no handler needs to
// change to benefit from this.
func limitRequestBody(limit int64) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			r.Body = http.MaxBytesReader(w, r.Body, limit)
			next.ServeHTTP(w, r)
		})
	}
}

type Dependencies struct {
	Auth           *auth.Handlers
	Sessions       *scs.SessionManager
	Queries        *db.Queries
	DB             *sql.DB
	StaticHandler  http.Handler
	AdminAllowlist map[string]struct{}
	// AdminAuth is the admin surface's own Discord OAuth handlers, wired up
	// by NewAdminRouter the same way Auth is wired up by NewRouter. It must
	// be a genuinely separate *auth.Handlers from Auth, not the same
	// instance reused: auth.NewDiscordOAuthConfig bakes the OAuth redirect
	// URI in at construction time from a baseURL string, so the admin
	// surface's handlers need to be built from cfg.AdminBaseURL, not
	// cfg.BaseURL -- see cmd/vault/main.go. The two *do* safely share the
	// same underlying *scs.SessionManager (Sessions, below): the resulting
	// session cookies are host-scoped (no Domain attribute is set), so a
	// player session cookie for the player hostname and an admin session
	// cookie for the admin hostname never collide or get sent to the wrong
	// origin, even though both are tracked in the same session store.
	AdminAuth *auth.Handlers
	// AdminStaticHandler serves the admin SPA's own build output (a
	// separate go:embed tree from StaticHandler's, so the admin bundle is
	// never reachable from the player-facing router and vice versa). See
	// vault/webadmin and cmd/vault/main.go.
	AdminStaticHandler http.Handler
	// ClientIPHeader is the header a trusted proxy puts the client's address
	// in, used for rate limiting. Empty ignores proxy headers. See clientIP.
	ClientIPHeader string
}

func NewRouter(deps Dependencies) http.Handler {
	r := chi.NewRouter()
	r.Use(limitRequestBody(maxRequestBodyBytes))
	r.Use(advertiseRequestKeys)
	r.Use(sameOriginWrites(deps.Auth))

	r.Get("/healthz", func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
		w.Write([]byte("ok"))
	})

	r.Get("/auth/discord/login", deps.Auth.Login)
	r.Get("/auth/discord/callback", deps.Auth.Callback)
	r.Post("/auth/logout", deps.Auth.Logout)

	playersHandler := &PlayersHandler{Sessions: deps.Sessions, Queries: deps.Queries}
	walletHandler := &WalletHandler{Sessions: deps.Sessions, Queries: deps.Queries, DB: deps.DB}
	adapterLinkHandler := &AdapterLinkHandler{Sessions: deps.Sessions, Queries: deps.Queries, DB: deps.DB}
	itemsImportHandler := &ItemsImportHandler{Sessions: deps.Sessions, Queries: deps.Queries, DB: deps.DB}
	sessionsHandler := &SessionsHandler{Sessions: deps.Sessions, Queries: deps.Queries, DB: deps.DB}
	shopHandler := &ShopHandler{Sessions: deps.Sessions, Queries: deps.Queries, DB: deps.DB}

	// link/start and link/poll are unauthenticated: the Minecraft mod has no
	// adapter token or session yet at this point in the device-code flow, so
	// these must sit outside the RequireAdapterTokenOrSession-guarded group.
	//
	// Start alone gets the rate limiter (r.With, scoped to just this one
	// route rather than r.Use over a whole group): it's the only one of the
	// two that writes a new row on every unauthenticated call. Poll only
	// ever reads/updates a row keyed by a code the caller must already know,
	// so it doesn't have Start's "anyone can make the vault do unbounded
	// writes" problem -- see this file's startLinkRateLimit/startLinkRateBurst
	// comment above for the chosen numbers and reasoning.
	//
	// Poll is POST, not GET (issue #72 item 3c): its code is a
	// bearer-equivalent credential (redeemable for a full adapter token), so
	// it belongs in a decoded JSON body, matching Confirm's existing pattern
	// in adapterlink.go, not a URL query parameter where it would land in
	// access logs, proxy logs, and browser history.
	r.With(newIPRateLimiter(startLinkRateLimit, startLinkRateBurst, deps.ClientIPHeader).middleware).
		Post("/api/adapter/link/start", adapterLinkHandler.Start)
	r.Post("/api/adapter/link/poll", adapterLinkHandler.Poll)

	// A game server calls these as itself, with its secret, before or instead of
	// naming a player. They stay outside the group below, so that neither a
	// dashboard session nor a mod token opens them.
	serverLinkHandler := &ServerLinkHandler{
		Queries:      deps.Queries,
		StartLimiter: newIPRateLimiter(startLinkRateLimit, startLinkRateBurst, ""),
	}
	server := r.With(auth.RequireServer(deps.Queries))
	server.Post("/api/server/link/start", serverLinkHandler.Start)
	server.Post("/api/server/link/poll", serverLinkHandler.Poll)
	server.Get("/api/server/players/{subjectId}", serverLinkHandler.Player)
	server.Post("/api/server/players/{subjectId}/unlink", serverLinkHandler.Unlink)

	// Shop listing is public price data, not tied to any player, so it sits
	// outside the guarded group too — unlike Buy/Sell, which debit/credit a
	// specific player's wallet and so need the identity RequireAdapterTokenOrSession
	// resolves.
	r.Get("/api/shop/{gameId}", shopHandler.List)
	// Public for the same reason: it is a setting of the vault, not of a player.
	modsHandler := &ModsHandler{Queries: deps.Queries}
	r.Get("/api/mods/{gameId}", modsHandler.List)

	r.Route("/api", func(r chi.Router) {
		r.Use(auth.RequireAdapterTokenOrSession(deps.Sessions, deps.Queries))
		// Managing the account takes a dashboard sign-in. A mod token or a
		// game server is for moving items, so it cannot link further
		// games, unlink them or spend coins on vault slots.
		signedIn := r.With(auth.RequireSession(deps.Sessions))
		signedIn.Post("/players/me/link-device", adapterLinkHandler.Confirm)
		signedIn.Post("/players/me/link-device/preview", adapterLinkHandler.Preview)
		signedIn.Get("/players/me/links", adapterLinkHandler.Links)
		signedIn.Delete("/players/me/links/{serverId}", adapterLinkHandler.RemoveLink)
		signedIn.Post("/players/me/adapter-tokens/revoke", adapterLinkHandler.Revoke)
		signedIn.Post("/players/me/vault-capacity/purchase", walletHandler.PurchaseSlots)
		r.Get("/players/me", playersHandler.Me)
		r.Get("/players/me/items", playersHandler.MyItems)
		r.Post("/players/me/items/import", itemsImportHandler.Import)
		r.Post("/players/me/items/import/preview", itemsImportHandler.Preview)
		r.Post("/players/me/items/import/hold", itemsImportHandler.Hold)
		r.Get("/players/me/wallet", walletHandler.Wallet)
		r.Get("/players/me/vault-capacity", walletHandler.VaultCapacity)
		r.Get("/players/me/sessions/active", sessionsHandler.Active)
		r.Post("/games/{gameId}/eligibility", sessionsHandler.Eligibility)
		r.Post("/sessions", sessionsHandler.Create)
		r.Get("/sessions/{id}", sessionsHandler.Get)
		r.Post("/sessions/{id}/claim", sessionsHandler.Claim)
		r.Post("/sessions/{id}/heartbeat", sessionsHandler.Heartbeat)
		r.Post("/sessions/{id}/reconcile", sessionsHandler.Reconcile)
		r.Post("/shop/{gameId}/buy", shopHandler.Buy)
		r.Post("/shop/{gameId}/sell", shopHandler.Sell)
		// sell-direct sells a stack straight out of the player's game
		// inventory, so it needs the same player identity buy/sell do --
		// it credits that player's wallet.
		r.Post("/shop/{gameId}/sell-direct", shopHandler.SellDirect)
	})

	if deps.StaticHandler != nil {
		r.NotFound(spaFallback(deps.StaticHandler))
	}

	return deps.Sessions.LoadAndSave(r)
}

// spaFallback serves the single-page app for any path no route matched, except
// under /api/, where an unknown route must be a plain 404 so that a client can
// tell this vault does not have it.
func spaFallback(static http.Handler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/api" || strings.HasPrefix(r.URL.Path, "/api/") {
			http.NotFound(w, r)
			return
		}
		static.ServeHTTP(w, r)
	}
}
