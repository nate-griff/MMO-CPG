package api

import (
	"database/sql"
	"encoding/json"
	"net/http"

	"github.com/go-chi/chi/v5"
	"github.com/google/uuid"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

type AdminCatalogHandler struct {
	Queries *db.Queries
	DB      *sql.DB
}

type gameItemMappingResponse struct {
	NativeItemID  string `json:"nativeItemId"`
	Category      string `json:"category"`
	Subcategory   string `json:"subcategory"`
	BaseTier      int64  `json:"baseTier"`
	Material      string `json:"material,omitempty"`
	Element       string `json:"element,omitempty"`
	MaxDurability *int64 `json:"maxDurability,omitempty"`
}

func toGameItemMappingResponse(m db.GameItemMapping) gameItemMappingResponse {
	resp := gameItemMappingResponse{
		NativeItemID: m.NativeItemID, Category: m.Category, Subcategory: m.Subcategory,
		BaseTier: m.BaseTier, Material: m.Material.String, Element: m.Element.String,
	}
	if m.MaxDurability.Valid {
		resp.MaxDurability = &m.MaxDurability.Int64
	}
	return resp
}

func (h *AdminCatalogHandler) List(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	rows, err := h.Queries.ListGameItemMappings(r.Context(), gameID)
	if err != nil {
		http.Error(w, "failed to load catalog", http.StatusInternalServerError)
		return
	}
	resp := make([]gameItemMappingResponse, 0, len(rows))
	for _, row := range rows {
		resp = append(resp, toGameItemMappingResponse(row))
	}
	writeJSON(w, resp)
}

// Replace fully overwrites the catalog for a game: it deletes every existing
// mapping row and re-inserts the request body's rows. This touches a
// potentially large number of rows across a delete-then-bulk-insert
// sequence, so per Global Constraint #3 it runs inside a single transaction
// (mirroring wallet.go's PurchaseSlots) — without it, a failure partway
// through the insert loop would leave the catalog half-deleted.
func (h *AdminCatalogHandler) Replace(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	var req []gameItemMappingResponse
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}

	// Validate all mappings before any write, mirroring adminshop.go's
	// Replace: a validation failure must not corrupt the database partway
	// through the delete-then-bulk-insert sequence below.
	//
	// baseTier is rejected outside [1, 10] rather than merely made safe for
	// ComputeTier's arithmetic (issue #108): a baseTier outside that range is
	// nonsensical for this game's tier system regardless of any overflow
	// concern -- Phase 1's economy has exactly 10 tiers, and ComputeTier's
	// capRemainder formula ((10 - baseTier) * 2) assumes a bounded baseTier
	// to begin with. This is admin-only input (an operator-authored catalog
	// upload), not hostile-player-reachable, but still worth rejecting at the
	// API boundary rather than trusting it silently.
	for _, m := range req {
		if m.BaseTier < 1 || m.BaseTier > 10 {
			http.Error(w, "baseTier must be between 1 and 10 for every mapping", http.StatusBadRequest)
			return
		}
	}

	ctx := r.Context()
	tx, err := h.DB.BeginTx(ctx, nil)
	if err != nil {
		http.Error(w, "failed to start transaction", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)

	if err := txQueries.DeleteGameItemMappings(ctx, gameID); err != nil {
		http.Error(w, "failed to clear existing catalog", http.StatusInternalServerError)
		return
	}
	for _, m := range req {
		var maxDur sql.NullInt64
		if m.MaxDurability != nil {
			maxDur = sql.NullInt64{Int64: *m.MaxDurability, Valid: true}
		}
		if _, err := txQueries.CreateGameItemMapping(ctx, db.CreateGameItemMappingParams{
			ID: uuid.NewString(), GameID: gameID, NativeItemID: m.NativeItemID,
			Category: m.Category, Subcategory: m.Subcategory, BaseTier: m.BaseTier,
			Material:      sql.NullString{String: m.Material, Valid: m.Material != ""},
			Element:       sql.NullString{String: m.Element, Valid: m.Element != ""},
			MaxDurability: maxDur,
		}); err != nil {
			http.Error(w, "failed to write catalog", http.StatusInternalServerError)
			return
		}
	}

	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to commit catalog replace", http.StatusInternalServerError)
		return
	}

	w.WriteHeader(http.StatusOK)
}
