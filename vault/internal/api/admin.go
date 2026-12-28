package api

import (
	"encoding/json"
	"net/http"

	"github.com/go-chi/chi/v5"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

type AdminHandler struct {
	Queries *db.Queries
}

type economyConfigResponse struct {
	StartingSlots     int64 `json:"startingSlots"`
	SlotsPerBand      int64 `json:"slotsPerBand"`
	BandBaseCost      int64 `json:"bandBaseCost"`
	BandGrowthPercent int64 `json:"bandGrowthPercent"`
	MaxSlots          int64 `json:"maxSlots"`
}

func toEconomyConfigResponse(cfg db.EconomyConfig) economyConfigResponse {
	return economyConfigResponse{
		StartingSlots:     cfg.StartingSlots,
		SlotsPerBand:      cfg.SlotsPerBand,
		BandBaseCost:      cfg.BandBaseCost,
		BandGrowthPercent: cfg.BandGrowthPercent,
		MaxSlots:          cfg.MaxSlots,
	}
}

func (h *AdminHandler) GetEconomyConfig(w http.ResponseWriter, r *http.Request) {
	cfg, err := h.Queries.GetEconomyConfig(r.Context())
	if err != nil {
		http.Error(w, "failed to load economy config", http.StatusInternalServerError)
		return
	}
	writeJSON(w, toEconomyConfigResponse(cfg))
}

func (h *AdminHandler) PutEconomyConfig(w http.ResponseWriter, r *http.Request) {
	var req economyConfigResponse
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	if req.StartingSlots < 1 || req.SlotsPerBand < 1 || req.BandBaseCost < 1 || req.BandGrowthPercent < 0 || req.MaxSlots < req.StartingSlots {
		http.Error(w, "invalid economy config values", http.StatusBadRequest)
		return
	}

	cfg, err := h.Queries.UpdateEconomyConfig(r.Context(), db.UpdateEconomyConfigParams{
		StartingSlots:     req.StartingSlots,
		SlotsPerBand:      req.SlotsPerBand,
		BandBaseCost:      req.BandBaseCost,
		BandGrowthPercent: req.BandGrowthPercent,
		MaxSlots:          req.MaxSlots,
	})
	if err != nil {
		http.Error(w, "failed to update economy config", http.StatusInternalServerError)
		return
	}
	writeJSON(w, toEconomyConfigResponse(cfg))
}

// NewAdminRouter builds the admin-only HTTP surface, meant to be served on
// its own listener (ADMIN_PORT) and reached at its own hostname
// (ADMIN_BASE_URL) -- a sibling origin to the player-facing router built by
// NewRouter, not a cross-origin dependency of it. Every request the admin
// SPA makes back to this router is therefore same-origin, so no CORS
// middleware is needed here (see the design doc superseding the original
// cross-port + CORS architecture, docs/superpowers/specs/2026-08-18-admin-subdomain-design.md).
//
// Every /admin/* route requires both a valid admin-surface session and
// Discord username on deps.AdminAllowlist. The session is established by
// this router's own /auth/discord/login + /auth/discord/callback routes
// (deps.AdminAuth) -- not by the player-facing router's session, even
// though both share the same underlying *scs.SessionManager. That's safe
// specifically because session cookies are host-scoped: a browser visiting
// the admin hostname for the first time has no cookie for that hostname at
// all, regardless of whether it's separately logged into the player-facing
// site, so it must complete its own OAuth round trip here.
func NewAdminRouter(deps Dependencies) http.Handler {
	r := chi.NewRouter()
	// See router.go's limitRequestBody/maxRequestBodyBytes: the same
	// uniform body-size cap NewRouter applies to the player-facing surface,
	// applied here too rather than left as a second, unbounded surface --
	// the catalog and shop-listing Replace handlers below decode a
	// caller-supplied JSON array of arbitrary length the same shape
	// itemsimport.go's Import does.
	r.Use(limitRequestBody(maxRequestBodyBytes))
	r.Use(sameOriginWrites(deps.AdminAuth))
	adminHandler := &AdminHandler{Queries: deps.Queries}
	adminCatalogHandler := &AdminCatalogHandler{Queries: deps.Queries, DB: deps.DB}
	adminShopHandler := &AdminShopHandler{Queries: deps.Queries, DB: deps.DB}
	adminLockedItemsHandler := &AdminLockedItemsHandler{Queries: deps.Queries}

	// The OAuth login/callback routes are unauthenticated, same as the
	// player router's: a browser hitting this hostname for the first time
	// has no session yet at this point in the OAuth dance, so these can't
	// sit behind RequireSession/RequireAdmin.
	r.Get("/auth/discord/login", deps.AdminAuth.Login)
	r.Get("/auth/discord/callback", deps.AdminAuth.Callback)
	r.Post("/auth/logout", deps.AdminAuth.Logout)

	r.Group(func(r chi.Router) {
		r.Use(auth.RequireSession(deps.Sessions))
		r.Use(auth.RequireAdmin(deps.Sessions, deps.Queries, deps.AdminAllowlist))
		r.Get("/admin/economy-config", adminHandler.GetEconomyConfig)
		r.Put("/admin/economy-config", adminHandler.PutEconomyConfig)
		r.Get("/admin/game-item-mappings/{gameId}", adminCatalogHandler.List)
		r.Put("/admin/game-item-mappings/{gameId}", adminCatalogHandler.Replace)
		r.Get("/admin/shop/{gameId}", adminShopHandler.List)
		r.Put("/admin/shop/{gameId}", adminShopHandler.Replace)
		r.Get("/admin/locked-items", adminLockedItemsHandler.List)
		r.Post("/admin/locked-items/{id}/resolve", adminLockedItemsHandler.Resolve)
	})

	// Anything that isn't one of the routes above (in particular, "/" and
	// every asset path the admin SPA needs) falls back to the admin SPA's
	// own static bundle -- the same pattern NewRouter uses for the
	// player-facing SPA, just pointed at a separate embedded filesystem
	// (deps.AdminStaticHandler, built from vault/webadmin rather than
	// vault/web) so the admin bundle is never reachable from the
	// player-facing router and vice versa.
	if deps.AdminStaticHandler != nil {
		r.NotFound(spaFallback(deps.AdminStaticHandler))
	}

	return deps.Sessions.LoadAndSave(r)
}
