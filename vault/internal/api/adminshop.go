package api

import (
	"database/sql"
	"encoding/json"
	"net/http"

	"github.com/go-chi/chi/v5"
	"github.com/google/uuid"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

type AdminShopHandler struct {
	Queries *db.Queries
	DB      *sql.DB
}

func (h *AdminShopHandler) List(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	rows, err := h.Queries.ListShopListings(r.Context(), gameID)
	if err != nil {
		http.Error(w, "failed to load shop", http.StatusInternalServerError)
		return
	}
	resp := make([]shopListingResponse, 0, len(rows))
	for _, row := range rows {
		resp = append(resp, shopListingResponse{Category: row.Category, Subcategory: row.Subcategory, SellPrice: row.SellPrice, BuyPrice: row.BuyPrice})
	}
	writeJSON(w, resp)
}

// Replace fully overwrites the shop listings for a game: it deletes every
// existing listing row and re-inserts the request body's rows. This touches a
// potentially large number of rows across a delete-then-bulk-insert
// sequence, so per Global Constraint #3 it runs inside a single transaction
// (mirroring wallet.go's PurchaseSlots and admincatalog.go's Replace) —
// without it, a failure partway through the insert loop would leave the shop
// half-deleted. Additionally, all listings are validated before any write:
// the non-negativity and buyPrice > sellPrice checks run against the entire
// request body before the delete, so a validation failure can't corrupt the
// database.
func (h *AdminShopHandler) Replace(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	var req []shopListingResponse
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}

	// Validate all listings before any write. The non-negativity checks mirror
	// the migration's CHECK (sell_price >= 0) / CHECK (buy_price >= 0) so a bad
	// PUT fails here with a clear message instead of relying solely on the DB
	// constraint -- a listing with both prices negative (e.g. sell_price
	// -1000000, buy_price -999999) would otherwise pass the relative
	// buyPrice > sellPrice check while making Sell debit the wallet and Buy
	// credit it.
	for _, listing := range req {
		if listing.SellPrice < 0 || listing.BuyPrice < 0 {
			http.Error(w, "sellPrice and buyPrice must be non-negative for every listing", http.StatusBadRequest)
			return
		}
		if listing.BuyPrice <= listing.SellPrice {
			http.Error(w, "buyPrice must exceed sellPrice for every listing", http.StatusBadRequest)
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

	if err := txQueries.DeleteShopListings(ctx, gameID); err != nil {
		http.Error(w, "failed to clear existing shop", http.StatusInternalServerError)
		return
	}
	for _, listing := range req {
		if _, err := txQueries.CreateShopListing(ctx, db.CreateShopListingParams{
			ID: uuid.NewString(), GameID: gameID, Category: listing.Category, Subcategory: listing.Subcategory,
			SellPrice: listing.SellPrice, BuyPrice: listing.BuyPrice,
		}); err != nil {
			http.Error(w, "failed to write shop listing", http.StatusInternalServerError)
			return
		}
	}

	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to commit shop replace", http.StatusInternalServerError)
		return
	}

	w.WriteHeader(http.StatusOK)
}
