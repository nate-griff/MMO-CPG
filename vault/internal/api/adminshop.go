package api

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"

	"github.com/go-chi/chi/v5"
	"github.com/google/uuid"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

type AdminShopHandler struct {
	Queries *db.Queries
	DB      *sql.DB
}

// loadShopListings reads a game's listings as the admin API represents them,
// along with their ETag. Replace passes its transaction's Queries, List the
// plain ones.
func loadShopListings(ctx context.Context, queries *db.Queries, gameID string) ([]shopListingResponse, string, error) {
	rows, err := queries.ListShopListings(ctx, gameID)
	if err != nil {
		return nil, "", err
	}
	resp := make([]shopListingResponse, 0, len(rows))
	for _, row := range rows {
		resp = append(resp, shopListingResponse{Category: row.Category, Subcategory: row.Subcategory, SellPrice: row.SellPrice, BuyPrice: row.BuyPrice})
	}
	etag, err := contentETag(resp)
	if err != nil {
		return nil, "", err
	}
	return resp, etag, nil
}

func (h *AdminShopHandler) List(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	resp, etag, err := loadShopListings(r.Context(), h.Queries, gameID)
	if err != nil {
		http.Error(w, "failed to load shop", http.StatusInternalServerError)
		return
	}
	w.Header().Set("ETag", etag)
	writeJSON(w, resp)
}

// crossGamePriceConflict describes the first listing that would let coins be
// made by buying a subcategory in one game and selling it in another, or ""
// when there is none.
func crossGamePriceConflict(listings []shopListingResponse, others []db.ShopListing) string {
	for _, listing := range listings {
		for _, other := range others {
			if other.Subcategory != listing.Subcategory {
				continue
			}
			if listing.BuyPrice <= other.SellPrice {
				return fmt.Sprintf("subcategory %q: buyPrice must exceed %d, which %s pays for it", listing.Subcategory, other.SellPrice, other.GameID)
			}
			if listing.SellPrice >= other.BuyPrice {
				return fmt.Sprintf("subcategory %q: sellPrice must be below %d, which %s charges for it", listing.Subcategory, other.BuyPrice, other.GameID)
			}
		}
	}
	return ""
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
//
// If-Match works exactly as it does for admincatalog.go's Replace: a stale
// ETag gets a 409 and changes nothing, a missing one overwrites.
func (h *AdminShopHandler) Replace(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	var req []shopListingResponse
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	// JSON null decodes without error into a nil slice, which would clear every
	// row. An explicit empty list is still accepted.
	if req == nil {
		http.Error(w, "request body must be a list", http.StatusBadRequest)
		return
	}

	// Validate all listings before any write. The non-negativity checks mirror
	// the migration's CHECK (sell_price >= 0) / CHECK (buy_price >= 0) so a bad
	// PUT fails here with a clear message instead of relying solely on the DB
	// constraint -- a listing with both prices negative (e.g. sell_price
	// -1000000, buy_price -999999) would otherwise pass the relative
	// buyPrice > sellPrice check while making Sell debit the wallet and Buy
	// credit it.
	//
	// The duplicate check mirrors shop_listings' UNIQUE(game_id, subcategory),
	// which would otherwise fail the insert with an unexplained 500.
	seenSubcategories := make(map[string]struct{}, len(req))
	for _, listing := range req {
		if strings.TrimSpace(listing.Category) == "" || strings.TrimSpace(listing.Subcategory) == "" {
			http.Error(w, "category and subcategory are required for every listing", http.StatusBadRequest)
			return
		}
		if _, dup := seenSubcategories[listing.Subcategory]; dup {
			http.Error(w, fmt.Sprintf("subcategory %q appears more than once", listing.Subcategory), http.StatusBadRequest)
			return
		}
		seenSubcategories[listing.Subcategory] = struct{}{}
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

	_, currentETag, err := loadShopListings(ctx, txQueries, gameID)
	if err != nil {
		http.Error(w, "failed to load existing shop", http.StatusInternalServerError)
		return
	}
	if !ifMatchAllows(r, currentETag) {
		http.Error(w, "The shop listings were changed after you loaded them, so nothing was saved. Reload them and make your changes again.", http.StatusConflict)
		return
	}

	// Coins are shared between games, so prices have to hold up across them
	// too: whatever one game charges for a subcategory has to be more than any
	// game pays for it. Checked here, inside the transaction, against what the
	// other games have saved.
	others, err := txQueries.ListOtherGamesShopListings(ctx, gameID)
	if err != nil {
		http.Error(w, "failed to load other shops", http.StatusInternalServerError)
		return
	}
	if msg := crossGamePriceConflict(req, others); msg != "" {
		http.Error(w, msg, http.StatusBadRequest)
		return
	}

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

	_, newETag, err := loadShopListings(ctx, txQueries, gameID)
	if err != nil {
		http.Error(w, "failed to load new shop", http.StatusInternalServerError)
		return
	}

	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to commit shop replace", http.StatusInternalServerError)
		return
	}

	w.Header().Set("ETag", newETag)
	w.WriteHeader(http.StatusOK)
}
