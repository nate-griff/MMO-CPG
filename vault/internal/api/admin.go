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

	return deps.Sessions.LoadAndSave(r)
}
