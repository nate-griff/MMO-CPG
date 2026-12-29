package api

import (
	"context"
	"encoding/json"
	"net/http"

	"github.com/alexedwards/scs/v2"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/catalog"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/models"
)

type PlayersHandler struct {
	Sessions *scs.SessionManager
	Queries  *db.Queries
}

func (h *PlayersHandler) Me(w http.ResponseWriter, r *http.Request) {
	playerID := auth.PlayerID(r, h.Sessions)
	row, err := h.Queries.GetPlayerByID(r.Context(), playerID)
	if err != nil {
		http.Error(w, "player not found", http.StatusInternalServerError)
		return
	}
	writeJSON(w, models.PlayerFromDB(row))
}

func (h *PlayersHandler) MyItems(w http.ResponseWriter, r *http.Request) {
	playerID := auth.PlayerID(r, h.Sessions)
	rows, err := h.Queries.ListItemsByOwner(r.Context(), playerID)
	if err != nil {
		http.Error(w, "failed to load items", http.StatusInternalServerError)
		return
	}
	items, err := models.CanonicalItemsFromDB(rows)
	if err != nil {
		http.Error(w, "failed to convert items", http.StatusInternalServerError)
		return
	}
	gameID := r.URL.Query().Get("gameId")
	if gameID == "" {
		writeJSON(w, items)
		return
	}
	writeJSON(w, h.withNativeIDs(r.Context(), gameID, items))
}

// ownedItemResponse is an item as one game knows it, so that an adapter can
// draw it.
type ownedItemResponse struct {
	models.CanonicalItem
	NativeItemID string `json:"nativeItemId,omitempty"`
}

// withNativeIDs names each item as gameID does. An item that the game's catalog
// has no name for keeps an empty one.
func (h *PlayersHandler) withNativeIDs(ctx context.Context, gameID string, items []models.CanonicalItem) []ownedItemResponse {
	type shape struct{ category, subcategory, material string }
	names := map[shape]string{}
	out := make([]ownedItemResponse, len(items))
	for i, item := range items {
		key := shape{item.Category, item.Subcategory, item.Material}
		name, seen := names[key]
		if !seen {
			mapping, err := catalog.ReverseLookup(ctx, h.Queries, gameID, item.Category, item.Subcategory, item.Material)
			if err == nil {
				name = mapping.NativeItemID
			}
			names[key] = name
		}
		out[i] = ownedItemResponse{CanonicalItem: item, NativeItemID: name}
	}
	return out
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	json.NewEncoder(w).Encode(v)
}
