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

// NewAdminRouter builds the admin-only HTTP surface, meant to be served on a
// separate listener (ADMIN_PORT) from the player-facing router built by
// NewRouter. Every route requires both a valid player session and Discord
// username on deps.AdminAllowlist.
func NewAdminRouter(deps Dependencies) http.Handler {
	r := chi.NewRouter()
	adminHandler := &AdminHandler{Queries: deps.Queries}
	adminCatalogHandler := &AdminCatalogHandler{Queries: deps.Queries, DB: deps.DB}
	adminShopHandler := &AdminShopHandler{Queries: deps.Queries, DB: deps.DB}

	r.Group(func(r chi.Router) {
		r.Use(auth.RequireSession(deps.Sessions))
		r.Use(auth.RequireAdmin(deps.Sessions, deps.Queries, deps.AdminAllowlist))
		r.Get("/admin/economy-config", adminHandler.GetEconomyConfig)
		r.Put("/admin/economy-config", adminHandler.PutEconomyConfig)
		r.Get("/admin/game-item-mappings/{gameId}", adminCatalogHandler.List)
		r.Put("/admin/game-item-mappings/{gameId}", adminCatalogHandler.Replace)
		r.Get("/admin/shop/{gameId}", adminShopHandler.List)
		r.Put("/admin/shop/{gameId}", adminShopHandler.Replace)
	})

	// CORS is applied as a plain http.Handler wrap around the whole chi
	// router, not as chi middleware registered inside the r.Group above.
	// chi's Group() attaches its middlewares per registered (method,
	// pattern) route at registration time -- since no route is ever
	// registered for the OPTIONS method (browsers synthesize the preflight
	// automatically; nothing here handles OPTIONS explicitly), an OPTIONS
	// request would never pass through that group's middleware chain at
	// all and would instead hit chi's built-in 405 Method Not Allowed
	// handling before the CORS middleware ever got a chance to run.
	// Wrapping the whole router here instead means every request --
	// matched, unmatched, any method -- passes through the CORS middleware
	// first.
	//
	// This also gets the ordering relative to auth right: a preflight
	// OPTIONS request never carries the session cookie (the fetch spec
	// omits credentials from preflights regardless of `credentials:
	// "include"` on the real request), so CORS has to run before
	// RequireSession/RequireAdmin or every real preflight would 401 before
	// the browser ever saw the CORS headers it's asking for.
	// newAdminCORS's middleware fully handles OPTIONS preflights itself
	// (sets headers, writes the response, returns) without ever calling
	// the wrapped chi router, so RequireSession and RequireAdmin still
	// gate every real GET/PUT exactly as before.
	corsWrapped := newAdminCORS(deps.BaseURL)(r)

	return deps.Sessions.LoadAndSave(corsWrapped)
}
