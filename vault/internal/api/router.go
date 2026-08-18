package api

import (
	"database/sql"
	"net/http"

	"github.com/alexedwards/scs/v2"
	"github.com/go-chi/chi/v5"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

type Dependencies struct {
	Auth           *auth.Handlers
	Sessions       *scs.SessionManager
	Queries        *db.Queries
	DB             *sql.DB
	StaticHandler  http.Handler
	AdminAllowlist map[string]struct{}
	// BaseURL is the vault's own known public origin (e.g.
	// "https://vault.example.com"), used by NewAdminRouter to compute the
	// single origin the admin CORS policy allows. See admincors.go.
	BaseURL string
	// AdminPort is the configured ADMIN_PORT, surfaced to the SPA via
	// GET /api/admin-port so it can build the admin listener's base URL at
	// runtime. See adminport.go.
	AdminPort string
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
	adminPortHandler := &AdminPortHandler{AdminPort: deps.AdminPort}

	// link/start and link/poll are unauthenticated: the Minecraft mod has no
	// adapter token or session yet at this point in the device-code flow, so
	// these must sit outside the RequireAdapterTokenOrSession-guarded group.
	r.Post("/api/adapter/link/start", adapterLinkHandler.Start)
	r.Get("/api/adapter/link/poll", adapterLinkHandler.Poll)

	// Shop listing is public price data, not tied to any player, so it sits
	// outside the guarded group too — unlike Buy/Sell, which debit/credit a
	// specific player's wallet and so need the identity RequireAdapterTokenOrSession
	// resolves.
	r.Get("/api/shop/{gameId}", shopHandler.List)

	r.Route("/api", func(r chi.Router) {
		r.Use(auth.RequireAdapterTokenOrSession(deps.Sessions, deps.Queries))
		// admin-port isn't sensitive (worst case a caller learns which port
		// the admin listener answers on, which is trivially discoverable by
		// port-scanning anyway) — it's session-protected only for
		// consistency with the rest of /api, not because leaking it would
		// be a real problem. It exists because ADMIN_PORT is
		// operator-configurable and the SPA is a static build baked into
		// the binary, so it can't know the configured port at build time.
		r.Get("/admin-port", adminPortHandler.Get)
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
