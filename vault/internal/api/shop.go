package api

import (
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"

	"github.com/alexedwards/scs/v2"
	"github.com/go-chi/chi/v5"
	"github.com/google/uuid"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/catalog"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/economy"
)

type ShopHandler struct {
	Sessions *scs.SessionManager
	Queries  *db.Queries
	DB       *sql.DB
}

type shopListingResponse struct {
	Category    string `json:"category"`
	Subcategory string `json:"subcategory"`
	SellPrice   int64  `json:"sellPrice"`
	BuyPrice    int64  `json:"buyPrice"`
}

func (h *ShopHandler) List(w http.ResponseWriter, r *http.Request) {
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

// Sell converts a Stored vault item back into wallet balance. The read of the
// caller's stored item (via GetStoredItemByOwnerAndSubcategory) through the
// quantity check to the update/delete and the wallet credit all run inside
// one transaction on txQueries (never h.Queries), matching wallet.go's
// PurchaseSlots pattern: the DB pool is capped at a single connection
// (cmd/vault/main.go's SetMaxOpenConns(1)), so no concurrent request can
// interleave between this read and its write.
func (h *ShopHandler) Sell(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	playerID := h.Sessions.GetString(r.Context(), auth.SessionKeyPlayerID)
	var req struct {
		Subcategory string `json:"subcategory"`
		Quantity    int64  `json:"quantity"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Quantity < 1 {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}

	tx, err := h.DB.BeginTx(r.Context(), nil)
	if err != nil {
		http.Error(w, "failed to start transaction", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)

	listing, err := txQueries.GetShopListingBySubcategory(r.Context(), db.GetShopListingBySubcategoryParams{GameID: gameID, Subcategory: req.Subcategory})
	if err != nil {
		http.Error(w, "item not sellable", http.StatusBadRequest)
		return
	}
	item, err := txQueries.GetStoredItemByOwnerAndSubcategory(r.Context(), db.GetStoredItemByOwnerAndSubcategoryParams{OwnerID: playerID, Subcategory: req.Subcategory})
	if err != nil || item.Quantity < req.Quantity {
		http.Error(w, "insufficient quantity in vault", http.StatusBadRequest)
		return
	}

	remaining := item.Quantity - req.Quantity
	if remaining > 0 {
		if _, err := txQueries.UpdateCanonicalItemQuantity(r.Context(), db.UpdateCanonicalItemQuantityParams{ID: item.ID, Quantity: remaining}); err != nil {
			http.Error(w, "failed to update item quantity", http.StatusInternalServerError)
			return
		}
	} else {
		if err := txQueries.DeleteCanonicalItem(r.Context(), item.ID); err != nil {
			http.Error(w, "failed to remove sold item", http.StatusInternalServerError)
			return
		}
	}

	payout := listing.SellPrice * req.Quantity
	newWallet, err := txQueries.CreditWallet(r.Context(), db.CreditWalletParams{Amount: payout, PlayerID: playerID})
	if err != nil {
		http.Error(w, "failed to credit wallet", http.StatusInternalServerError)
		return
	}
	if _, err := txQueries.CreateWalletTransaction(r.Context(), db.CreateWalletTransactionParams{
		ID: uuid.NewString(), PlayerID: playerID, Amount: payout, BalanceAfter: newWallet.Balance, Reason: "shop_sell",
	}); err != nil {
		http.Error(w, "failed to record transaction", http.StatusInternalServerError)
		return
	}
	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to commit sale", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]int64{"balance": newWallet.Balance})
}

// sellDirectRequest is the body of POST /api/shop/{gameId}/sell-direct. It
// names the item the way the game does, not the way the vault does, because
// the caller is holding a physical stack and has no canonical item to point
// at -- the same reason importItemRequest in itemsimport.go takes a
// nativeItemId, and the field names deliberately match its.
type sellDirectRequest struct {
	NativeItemID string `json:"nativeItemId"`
	Quantity     int64  `json:"quantity"`
}

// SellDirect sells a stack straight out of the player's game inventory,
// without it ever having been imported into the vault.
//
// # Why this mints nothing
//
// Sell above requires a Stored canonical_items row to exist and debits it. An
// inventory item that was never imported has no such row, and the obvious
// implementation -- mint one, then immediately sell it -- would be pure
// overhead plus two ways to get the tier/material/stats wrong, because the
// shop does not price on any of them: GetShopListingBySubcategory keys on
// (game, subcategory) alone, and neither Sell nor Buy reads tier, durability
// or enchantments to value a trade. So the whole transaction is: resolve the
// native item id to a subcategory with the same catalog.ForwardLookup that
// Import uses (which is what keeps the native-id -> subcategory mapping
// server-side, where it already lives, instead of duplicating it in the mod),
// confirm that subcategory has a listing, and credit the wallet. No
// canonical_items row is created or touched -- TestSellDirectCreditsWalletWithoutMintingAnItem
// asserts that directly, since a regression there would be invisible from the
// wallet balance alone.
//
// # Why rejections are a plain 400
//
// Import answers per-item refusals inside a 200 body because it takes a batch
// and has to say which entries survived. This takes one item, so it follows
// this file's own convention instead: Sell and Buy reject an unsellable
// subcategory or an insufficient quantity with http.Error(...,
// StatusBadRequest), and so does this. That is load-bearing for the caller --
// the mod walks the inventory one stack at a time and uses the status code to
// decide between "this stack isn't sellable, skip it and carry on" (400) and
// "the vault is unhappy, stop hammering it" (anything else), which is why a
// driver failure below is a 500 rather than being folded into the 400 the way
// Sell's single error branch folds them.
//
// The wallet transaction's reason is "shop_sell_direct" rather than
// "shop_sell" so wallet history can still tell the two apart -- they debit
// entirely different things (nothing here, a vault row there) despite paying
// out at the same rate.
func (h *ShopHandler) SellDirect(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	playerID := h.Sessions.GetString(r.Context(), auth.SessionKeyPlayerID)
	var req sellDirectRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Quantity < 1 {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}

	tx, err := h.DB.BeginTx(r.Context(), nil)
	if err != nil {
		http.Error(w, "failed to start transaction", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)

	mapping, err := catalog.ForwardLookup(r.Context(), txQueries, gameID, req.NativeItemID)
	if errors.Is(err, catalog.ErrNotFound) {
		http.Error(w, "unsupported item", http.StatusBadRequest)
		return
	} else if err != nil {
		http.Error(w, "failed to look up item", http.StatusInternalServerError)
		return
	}
	listing, err := txQueries.GetShopListingBySubcategory(r.Context(), db.GetShopListingBySubcategoryParams{GameID: gameID, Subcategory: mapping.Subcategory})
	if errors.Is(err, sql.ErrNoRows) {
		http.Error(w, "item not sellable", http.StatusBadRequest)
		return
	} else if err != nil {
		http.Error(w, "failed to load shop listing", http.StatusInternalServerError)
		return
	}

	payout := listing.SellPrice * req.Quantity
	newWallet, err := txQueries.CreditWallet(r.Context(), db.CreditWalletParams{Amount: payout, PlayerID: playerID})
	if err != nil {
		http.Error(w, "failed to credit wallet", http.StatusInternalServerError)
		return
	}
	if _, err := txQueries.CreateWalletTransaction(r.Context(), db.CreateWalletTransactionParams{
		ID: uuid.NewString(), PlayerID: playerID, Amount: payout, BalanceAfter: newWallet.Balance, Reason: "shop_sell_direct",
	}); err != nil {
		http.Error(w, "failed to record transaction", http.StatusInternalServerError)
		return
	}
	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to commit sale", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]int64{"balance": newWallet.Balance})
}

// Buy debits the wallet and mints a new canonical item. Everything from the
// balance/capacity checks through the wallet debit and item mint runs inside
// one transaction on txQueries, same as Sell above and wallet.go's
// PurchaseSlots.
//
// The minted item's Tier: 1, unset Material (NULL), and
// OriginItemID: "shop:"+subcategory are placeholders distinct from a real
// import: a shop-bought resource has no native durability/enchantment data to
// derive a tier from, and its origin is the shop, not a native item id a
// catalog reverse-lookup would resolve. A shop-bought item claimed back into
// Minecraft still resolves correctly because Task 8's claim flow
// (loadSessionItems in sessions.go) never reads Tier/OriginItemID to find the
// native item to spawn — it calls catalog.ReverseLookup(gameID, category,
// subcategory, material) and Task 1's seeded material/building-block
// game_item_mappings rows also have a NULL material, so the empty Material
// here matches them exactly. See TestBuyThenClaimBackResolvesNativeItemID in
// shop_test.go, which exercises this exact path end-to-end rather than
// trusting it by construction.
func (h *ShopHandler) Buy(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	playerID := h.Sessions.GetString(r.Context(), auth.SessionKeyPlayerID)
	var req struct {
		Subcategory string `json:"subcategory"`
		Quantity    int64  `json:"quantity"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Quantity < 1 {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}

	tx, err := h.DB.BeginTx(r.Context(), nil)
	if err != nil {
		http.Error(w, "failed to start transaction", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)

	listing, err := txQueries.GetShopListingBySubcategory(r.Context(), db.GetShopListingBySubcategoryParams{GameID: gameID, Subcategory: req.Subcategory})
	if err != nil {
		http.Error(w, "item not buyable", http.StatusBadRequest)
		return
	}
	cost := listing.BuyPrice * req.Quantity
	wallet, err := txQueries.GetWalletByPlayerID(r.Context(), playerID)
	if err != nil {
		http.Error(w, "failed to load wallet", http.StatusInternalServerError)
		return
	}
	if wallet.Balance < cost {
		http.Error(w, "insufficient balance", http.StatusBadRequest)
		return
	}
	used, err := txQueries.CountStoredItemsByOwner(r.Context(), playerID)
	if err != nil {
		http.Error(w, "failed to check capacity", http.StatusInternalServerError)
		return
	}
	cap, err := txQueries.GetVaultCapacityByPlayerID(r.Context(), playerID)
	if err != nil {
		http.Error(w, "failed to load capacity", http.StatusInternalServerError)
		return
	}
	if !economy.HasCapacity(used, cap.Slots) {
		http.Error(w, "vault full", http.StatusBadRequest)
		return
	}

	newWallet, err := txQueries.DebitWallet(r.Context(), db.DebitWalletParams{Amount: cost, PlayerID: playerID})
	if err != nil {
		http.Error(w, "failed to debit wallet", http.StatusInternalServerError)
		return
	}
	if _, err := txQueries.CreateWalletTransaction(r.Context(), db.CreateWalletTransactionParams{
		ID: uuid.NewString(), PlayerID: playerID, Amount: -cost, BalanceAfter: newWallet.Balance, Reason: "shop_buy",
	}); err != nil {
		http.Error(w, "failed to record transaction", http.StatusInternalServerError)
		return
	}
	// Stack onto an existing shop-bought row for this subcategory if one is
	// still Stored, rather than always minting a new row -- see
	// GetStoredItemByOwnerAndOrigin's own comment for why matching on
	// origin_item_id (not subcategory alone) is what makes this safe: every
	// shop purchase of a given subcategory mints the exact same
	// tier/material/stats/tags, so any two such rows are true duplicates,
	// unlike an imported item of the same subcategory which is not.
	existing, err := txQueries.GetStoredItemByOwnerAndOrigin(r.Context(), db.GetStoredItemByOwnerAndOriginParams{
		OwnerID: playerID, OriginGame: gameID, OriginItemID: "shop:" + req.Subcategory,
	})
	switch {
	case err == nil:
		if _, err := txQueries.UpdateCanonicalItemQuantity(r.Context(), db.UpdateCanonicalItemQuantityParams{
			ID: existing.ID, Quantity: existing.Quantity + req.Quantity,
		}); err != nil {
			http.Error(w, "failed to stack purchased item", http.StatusInternalServerError)
			return
		}
	case errors.Is(err, sql.ErrNoRows):
		if _, err := txQueries.CreateCanonicalItem(r.Context(), db.CreateCanonicalItemParams{
			ID: uuid.NewString(), OwnerID: playerID, Category: listing.Category, Subcategory: listing.Subcategory,
			Tier: 1, StatsJson: "{}", Quantity: req.Quantity, OriginGame: gameID, OriginItemID: "shop:" + req.Subcategory, TagsJson: "[]",
		}); err != nil {
			http.Error(w, "failed to mint purchased item", http.StatusInternalServerError)
			return
		}
	default:
		http.Error(w, "failed to check for an existing stack", http.StatusInternalServerError)
		return
	}
	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to commit purchase", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]int64{"balance": newWallet.Balance})
}
