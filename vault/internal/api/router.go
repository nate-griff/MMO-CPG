package api

import (
	"database/sql"
	"net/http"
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
}

func NewRouter(deps Dependencies) http.Handler {
	r := chi.NewRouter()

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
	r.With(newIPRateLimiter(startLinkRateLimit, startLinkRateBurst).middleware).
		Post("/api/adapter/link/start", adapterLinkHandler.Start)
	r.Post("/api/adapter/link/poll", adapterLinkHandler.Poll)

	// Shop listing is public price data, not tied to any player, so it sits
	// outside the guarded group too — unlike Buy/Sell, which debit/credit a
	// specific player's wallet and so need the identity RequireAdapterTokenOrSession
	// resolves.
	r.Get("/api/shop/{gameId}", shopHandler.List)

	r.Route("/api", func(r chi.Router) {
		r.Use(auth.RequireAdapterTokenOrSession(deps.Sessions, deps.Queries))
		r.Get("/players/me", playersHandler.Me)
		r.Get("/players/me/items", playersHandler.MyItems)
		r.Post("/players/me/items/import", itemsImportHandler.Import)
		r.Get("/players/me/wallet", walletHandler.Wallet)
		r.Get("/players/me/vault-capacity", walletHandler.VaultCapacity)
		r.Post("/players/me/vault-capacity/purchase", walletHandler.PurchaseSlots)
		r.Post("/players/me/link-device", adapterLinkHandler.Confirm)
		r.Get("/players/me/sessions/active", sessionsHandler.Active)
		r.Post("/games/{gameId}/eligibility", sessionsHandler.Eligibility)
		r.Post("/sessions", sessionsHandler.Create)
		r.Get("/sessions/{id}", sessionsHandler.Get)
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
		r.NotFound(deps.StaticHandler.ServeHTTP)
	}

	return deps.Sessions.LoadAndSave(r)
}
