package api

import (
	"database/sql"
	"encoding/json"
	"errors"
	"log"
	"net/http"

	"github.com/go-chi/chi/v5"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// AdminLockedItemsHandler lets an administrator settle items the abandon
// sweep Locked (see internal/reconcile). It must only ever be mounted on the
// admin router: the player may still hold a Locked item in game, so a player
// who could unlock their own items could duplicate them at will.
type AdminLockedItemsHandler struct {
	Queries *db.Queries
}

type lockedItemResponse struct {
	ID            string `json:"id"`
	OwnerID       string `json:"ownerId"`
	OwnerUsername string `json:"ownerUsername"`
	Category      string `json:"category"`
	Subcategory   string `json:"subcategory"`
	Material      string `json:"material,omitempty"`
	Quantity      int64  `json:"quantity"`
	OriginGame    string `json:"originGame"`
	SessionID     string `json:"sessionId,omitempty"`
}

func (h *AdminLockedItemsHandler) List(w http.ResponseWriter, r *http.Request) {
	rows, err := h.Queries.ListLockedItems(r.Context())
	if err != nil {
		http.Error(w, "failed to load locked items", http.StatusInternalServerError)
		return
	}
	resp := make([]lockedItemResponse, 0, len(rows))
	for _, row := range rows {
		resp = append(resp, lockedItemResponse{
			ID: row.ID, OwnerID: row.OwnerID, OwnerUsername: row.OwnerUsername,
			Category: row.Category, Subcategory: row.Subcategory, Material: row.Material.String,
			Quantity: row.Quantity, OriginGame: row.OriginGame, SessionID: row.CheckedOutToSessionID.String,
		})
	}
	writeJSON(w, resp)
}

// Resolve settles one Locked item: "return" puts it back in its owner's vault
// (or marks it Consumed if none of it is left), "discard" marks it Consumed.
func (h *AdminLockedItemsHandler) Resolve(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	itemID := chi.URLParam(r, "id")
	var req struct {
		Action string `json:"action"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	var vaultState string
	switch req.Action {
	case "return":
		vaultState = "Stored"
	case "discard":
		vaultState = "Consumed"
	default:
		http.Error(w, `action must be "return" or "discard"`, http.StatusBadRequest)
		return
	}

	if vaultState == "Stored" {
		// Nothing is left of an item whose last report was quantity 0, so
		// returning it would only fill a vault slot with an empty row. The
		// quantity of a Locked item changes only when a late report settles it,
		// and the write below then finds nothing Locked, or an unconfirmed item
		// whose quantity is untouched, so reading it before the write is safe. A missing
		// item is left for the write below to report.
		item, err := h.Queries.GetCanonicalItemByID(ctx, itemID)
		if err != nil && !errors.Is(err, sql.ErrNoRows) {
			http.Error(w, "failed to load item", http.StatusInternalServerError)
			return
		}
		if err == nil && item.Quantity <= 0 {
			vaultState = "Consumed"
		}
	}

	_, err := h.Queries.ResolveLockedItem(ctx, db.ResolveLockedItemParams{ID: itemID, VaultState: vaultState})
	if errors.Is(err, sql.ErrNoRows) {
		// Nothing was written; this read only picks the error to report.
		_, err := h.Queries.GetCanonicalItemByID(ctx, itemID)
		switch {
		case err == nil:
			http.Error(w, "item is no longer locked", http.StatusConflict)
		case errors.Is(err, sql.ErrNoRows):
			http.Error(w, "item not found", http.StatusNotFound)
		default:
			http.Error(w, "failed to load item", http.StatusInternalServerError)
		}
		return
	}
	if err != nil {
		http.Error(w, "failed to resolve item", http.StatusInternalServerError)
		return
	}
	log.Printf("admin resolved locked item %s: %s", itemID, req.Action)
	w.WriteHeader(http.StatusOK)
}
