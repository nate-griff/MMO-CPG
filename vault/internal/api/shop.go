package api

import (
	"database/sql"
	"encoding/json"
	"errors"
	"log"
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

// shopListingResponse's NativeItemID is issue #57's addition: the mod-side
// row Sell button needs to go from "this row is Coal" to "look for
// minecraft:coal in the player's inventory" when selling from Inventory
// rather than Vault (see ShopTab.java's sell-source toggle), and the client
// has no catalog of its own to do that translation. omitempty matches the
// graceful-degradation contract below: a listing with no resolvable mapping
// simply has no key in the JSON at all, rather than an empty string that a
// careless caller might treat as a real (if odd) native item id.
type shopListingResponse struct {
	Category     string `json:"category"`
	Subcategory  string `json:"subcategory"`
	SellPrice    int64  `json:"sellPrice"`
	BuyPrice     int64  `json:"buyPrice"`
	NativeItemID string `json:"nativeItemId,omitempty"`
}

// List includes each listing's native item id, resolved the same way Buy's
// minted items and the claim flow's loadSessionItems (sessions.go) resolve
// one: catalog.ReverseLookup(gameID, category, subcategory, material) with
// an empty material, matching the NULL material on every seeded
// material/building-block game_item_mappings row (see Buy's own doc comment
// for why that empty material is correct for a shop-priced subcategory).
//
// A ReverseLookup miss -- or any other lookup error -- is logged and the
// field left unset rather than failing the whole request, the same
// "omit this one entry, don't break the list" treatment loadSessionItems
// gives an unmapped checked-out item. Nothing about a shop's price list
// should be unreachable because one row's catalog mapping is missing or
// briefly broken (e.g. mid-edit via AdminCatalogHandler.Replace).
func (h *ShopHandler) List(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	rows, err := h.Queries.ListShopListings(r.Context(), gameID)
	if err != nil {
		http.Error(w, "failed to load shop", http.StatusInternalServerError)
		return
	}
	resp := make([]shopListingResponse, 0, len(rows))
	for _, row := range rows {
		listing := shopListingResponse{Category: row.Category, Subcategory: row.Subcategory, SellPrice: row.SellPrice, BuyPrice: row.BuyPrice}
		if mapping, err := catalog.ReverseLookup(r.Context(), h.Queries, gameID, row.Category, row.Subcategory, ""); err == nil {
			listing.NativeItemID = mapping.NativeItemID
		} else {
			log.Printf("shop listing %s/%s/%s: no catalog mapping, omitting nativeItemId: %v", gameID, row.Category, row.Subcategory, err)
		}
		resp = append(resp, listing)
	}
	writeJSON(w, resp)
}

// Sell converts Stored vault items back into wallet balance. The read of the
// caller's stored items (via ListStoredItemsByOwnerAndSubcategory) through
// the quantity check to the update/delete and the wallet credit all run
// inside one transaction on txQueries (never h.Queries), matching wallet.go's
// PurchaseSlots pattern: every BeginTx in this process runs BEGIN IMMEDIATE
// (issue #86, dsnPragmas' _txlock=immediate in cmd/vault/main.go), which
// acquires SQLite's write lock at BeginTx itself, before any statement --
// read or write -- runs. So nothing can interleave inside this transaction,
// regardless of how many connections the pool holds.
//
// A player's Stored holdings for a subcategory are routinely split across
// more than one canonical_items row -- stacking is conditional (a shop
// purchase and an import of the same subcategory land in separate rows, and
// imports that differ in any stat/tag are separate rows too, see
// GetStoredItemByOwnerAndOrigin/GetStoredItemByOwnerAndShape's own comments)
// -- so this sums every row rather than trusting a single row to cover the
// whole request (issue #67). Rows are debited oldest-first (the query's own
// ORDER BY created_at), stopping as soon as the requested quantity is
// satisfied; a row that's fully consumed is deleted, a partially-consumed
// row has its quantity updated down, matching the single-row version's two
// branches.
func (h *ShopHandler) Sell(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	caller := auth.CallerFrom(r, h.Sessions)
	playerID := caller.PlayerID
	if !allowGame(w, caller, gameID) {
		return
	}
	var req struct {
		Subcategory string `json:"subcategory"`
		Quantity    int64  `json:"quantity"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Quantity < 1 || req.Quantity > economy.MaxTradeQuantity {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	key, ok := readRequestKey(w, r, req)
	if !ok {
		return
	}

	tx, err := h.DB.BeginTx(r.Context(), nil)
	if err != nil {
		http.Error(w, "failed to start transaction", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)
	if key.replay(r.Context(), w, txQueries, playerID) {
		return
	}

	listing, err := txQueries.GetShopListingBySubcategory(r.Context(), db.GetShopListingBySubcategoryParams{GameID: gameID, Subcategory: req.Subcategory})
	if errors.Is(err, sql.ErrNoRows) {
		http.Error(w, "item not sellable", http.StatusBadRequest)
		return
	} else if err != nil {
		http.Error(w, "failed to load shop listing", http.StatusInternalServerError)
		return
	}
	items, err := txQueries.ListStoredItemsByOwnerAndSubcategory(r.Context(), db.ListStoredItemsByOwnerAndSubcategoryParams{OwnerID: playerID, Subcategory: req.Subcategory, OriginGame: gameID})
	if err != nil {
		http.Error(w, "failed to load stored items", http.StatusInternalServerError)
		return
	}
	var total int64
	for _, item := range items {
		// Stop once there is enough, so that the sum cannot overflow.
		if total >= req.Quantity {
			break
		}
		total += item.Quantity
	}
	if total < req.Quantity {
		http.Error(w, "insufficient quantity in vault", http.StatusBadRequest)
		return
	}

	// Independent of the MaxTradeQuantity ceiling above: AdminShopHandler.Replace
	// lets SellPrice be set arbitrarily high with no upper bound of its own, so
	// this handler must not trust that a bounded quantity times an unbounded
	// price stays within int64 (issue #87 -- Buy and SellDirect already guarded
	// this the same way for issues #61/#62; Sell was missed).
	//
	// This check runs before any row is mutated below, matching Buy's and
	// SellDirect's check-then-mutate structure (Should-fix #8): today the
	// mutation loop and this check both run inside the same BEGIN IMMEDIATE
	// transaction with a deferred rollback, so a rejection here already
	// discards any mutation that happened first -- but ordering it this way
	// keeps that true by construction rather than by relying on the
	// transaction never being split.
	payout, ok := economy.SafeMultiply(listing.SellPrice, req.Quantity)
	if !ok {
		http.Error(w, "sale payout is too large", http.StatusBadRequest)
		return
	}

	needed := req.Quantity
	// The payout is one sum, so it is only as trusted as the least trusted row
	// it draws on.
	vouchedBy := auth.VouchedByVault
	for _, item := range items {
		if needed <= 0 {
			break
		}
		take := item.Quantity
		if take > needed {
			take = needed
		}
		remaining := item.Quantity - take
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
		needed -= take
		vouchedBy = auth.LeastTrusted(vouchedBy, item.VouchedBy)
	}

	newWallet, err := txQueries.CreditWallet(r.Context(), db.CreditWalletParams{Amount: payout, PlayerID: playerID})
	if err != nil {
		http.Error(w, "failed to credit wallet", http.StatusInternalServerError)
		return
	}
	if _, err := txQueries.CreateWalletTransaction(r.Context(), db.CreateWalletTransactionParams{
		ID: uuid.NewString(), PlayerID: playerID, Amount: payout, BalanceAfter: newWallet.Balance, Reason: "shop_sell", VouchedBy: vouchedBy,
	}); err != nil {
		http.Error(w, "failed to record transaction", http.StatusInternalServerError)
		return
	}
	response := map[string]int64{"balance": newWallet.Balance}
	if err := key.record(r.Context(), txQueries, playerID, response); err != nil {
		http.Error(w, "failed to record request", http.StatusInternalServerError)
		return
	}
	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to commit sale", http.StatusInternalServerError)
		return
	}
	writeJSON(w, response)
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
	caller := auth.CallerFrom(r, h.Sessions)
	playerID := caller.PlayerID
	if !allowGame(w, caller, gameID) {
		return
	}
	var req sellDirectRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Quantity < 1 || req.Quantity > economy.MaxTradeQuantity {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	key, ok := readRequestKey(w, r, req)
	if !ok {
		return
	}

	tx, err := h.DB.BeginTx(r.Context(), nil)
	if err != nil {
		http.Error(w, "failed to start transaction", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)
	if key.replay(r.Context(), w, txQueries, playerID) {
		return
	}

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

	// Independent of the MaxTradeQuantity ceiling above: AdminShopHandler.Replace
	// lets SellPrice be set arbitrarily high with no upper bound of its own, so
	// this handler must not trust that a bounded quantity times an unbounded
	// price stays within int64 (issue #62).
	payout, ok := economy.SafeMultiply(listing.SellPrice, req.Quantity)
	if !ok {
		http.Error(w, "sale payout is too large", http.StatusBadRequest)
		return
	}
	newWallet, err := txQueries.CreditWallet(r.Context(), db.CreditWalletParams{Amount: payout, PlayerID: playerID})
	if err != nil {
		http.Error(w, "failed to credit wallet", http.StatusInternalServerError)
		return
	}
	if _, err := txQueries.CreateWalletTransaction(r.Context(), db.CreateWalletTransactionParams{
		ID: uuid.NewString(), PlayerID: playerID, Amount: payout, BalanceAfter: newWallet.Balance, Reason: "shop_sell_direct", VouchedBy: caller.VouchedBy(),
	}); err != nil {
		http.Error(w, "failed to record transaction", http.StatusInternalServerError)
		return
	}
	response := map[string]int64{"balance": newWallet.Balance}
	if err := key.record(r.Context(), txQueries, playerID, response); err != nil {
		http.Error(w, "failed to record request", http.StatusInternalServerError)
		return
	}
	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to commit sale", http.StatusInternalServerError)
		return
	}
	writeJSON(w, response)
}

// Buy debits the wallet and mints a new canonical item. Everything from the
// balance/capacity checks through the wallet debit and item mint runs inside
// one transaction on txQueries, same as Sell above and wallet.go's
// PurchaseSlots.
//
// The minted item's Tier is resolved via the same catalog.ReverseLookup(gameID,
// category, subcategory, "") call List above already makes: game_item_mappings'
// base_tier is a static, per-item-type catalog property, not something that
// requires durability/enchantment data to look up, and economy.ComputeTier
// only adds an enchantment bonus on top of that base -- a freshly-bought item
// has no enchantments, so its tier is simply the mapping's BaseTier. A miss
// (catalog.ErrNotFound -- a shop listing with no corresponding catalog
// mapping, e.g. AdminShopHandler.Replace and AdminCatalogHandler.Replace
// edited independently of each other) falls back to Tier: 1 rather than
// failing the purchase, the same tolerant "degrade the value, don't block the
// request" treatment List gives the same kind of lookup miss at shop.go:68.
// Any other lookup error (a real DB failure) fails the request like the rest
// of Buy's unexpected-DB-error handling.
//
// unset Material (NULL) and OriginItemID: "shop:"+subcategory remain
// placeholders distinct from a real import: the shop-bought item's origin is
// the shop, not a native item id a catalog reverse-lookup would resolve. A
// shop-bought item claimed back into Minecraft still resolves correctly
// because Task 8's claim flow (loadSessionItems in sessions.go) never reads
// OriginItemID to find the native item to spawn — it calls
// catalog.ReverseLookup(gameID, category, subcategory, material) and Task 1's
// seeded material/building-block game_item_mappings rows also have a NULL
// material, so the empty Material here matches them exactly. See
// TestBuyThenClaimBackResolvesNativeItemID in shop_test.go, which exercises
// this exact path end-to-end rather than trusting it by construction.
func (h *ShopHandler) Buy(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	caller := auth.CallerFrom(r, h.Sessions)
	playerID := caller.PlayerID
	if !allowGame(w, caller, gameID) {
		return
	}
	var req struct {
		Subcategory string `json:"subcategory"`
		Quantity    int64  `json:"quantity"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Quantity < 1 || req.Quantity > economy.MaxTradeQuantity {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	key, ok := readRequestKey(w, r, req)
	if !ok {
		return
	}

	tx, err := h.DB.BeginTx(r.Context(), nil)
	if err != nil {
		http.Error(w, "failed to start transaction", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)
	if key.replay(r.Context(), w, txQueries, playerID) {
		return
	}

	listing, err := txQueries.GetShopListingBySubcategory(r.Context(), db.GetShopListingBySubcategoryParams{GameID: gameID, Subcategory: req.Subcategory})
	if errors.Is(err, sql.ErrNoRows) {
		http.Error(w, "item not buyable", http.StatusBadRequest)
		return
	} else if err != nil {
		http.Error(w, "failed to load shop listing", http.StatusInternalServerError)
		return
	}
	// Independent of the MaxTradeQuantity ceiling above: AdminShopHandler.Replace
	// lets BuyPrice be set arbitrarily high with no upper bound of its own, so
	// this handler must not trust that a bounded quantity times an unbounded
	// price stays within int64 (issue #61 -- the overflowing multiplication
	// used to wrap to a negative cost, which then made DebitWallet credit the
	// wallet instead of debiting it).
	cost, ok := economy.SafeMultiply(listing.BuyPrice, req.Quantity)
	if !ok {
		http.Error(w, "purchase cost is too large", http.StatusBadRequest)
		return
	}
	wallet, err := txQueries.GetWalletByPlayerID(r.Context(), playerID)
	if err != nil {
		http.Error(w, "failed to load wallet", http.StatusInternalServerError)
		return
	}
	if wallet.Balance < cost {
		http.Error(w, "insufficient balance", http.StatusBadRequest)
		return
	}

	newWallet, err := txQueries.DebitWallet(r.Context(), db.DebitWalletParams{Amount: cost, PlayerID: playerID})
	if err != nil {
		http.Error(w, "failed to debit wallet", http.StatusInternalServerError)
		return
	}
	if _, err := txQueries.CreateWalletTransaction(r.Context(), db.CreateWalletTransactionParams{
		ID: uuid.NewString(), PlayerID: playerID, Amount: -cost, BalanceAfter: newWallet.Balance, Reason: "shop_buy", VouchedBy: auth.VouchedByVault,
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
		OwnerID: playerID, OriginGame: gameID, OriginItemID: "shop:" + req.Subcategory, VouchedBy: auth.VouchedByVault,
	})
	switch {
	case err == nil:
		// Same backstop as import's stacking add: unreachable in practice, and
		// a server error rather than a wrapped quantity if it ever is reached.
		newQuantity, ok := economy.SafeAdd(existing.Quantity, req.Quantity)
		if !ok {
			log.Printf("stacking purchase onto item %s would overflow quantity (existing=%d, adding=%d)", existing.ID, existing.Quantity, req.Quantity)
			http.Error(w, "failed to stack purchased item", http.StatusInternalServerError)
			return
		}
		if _, err := txQueries.UpdateCanonicalItemQuantity(r.Context(), db.UpdateCanonicalItemQuantityParams{
			ID: existing.ID, Quantity: newQuantity,
		}); err != nil {
			http.Error(w, "failed to stack purchased item", http.StatusInternalServerError)
			return
		}
	case errors.Is(err, sql.ErrNoRows):
		// Only a new row takes a slot, so a full vault can still buy more of
		// a stack it already holds (handled above). Refusing here is safe
		// after the debit: the deferred rollback undoes it.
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
		// The listing's base tier comes from the catalog, the same
		// ReverseLookup call List makes above, resolved inside this
		// transaction (txQueries, not h.Queries). A missing mapping degrades
		// to the placeholder Tier: 1 rather than failing the purchase; any
		// other lookup error is a real DB failure and fails the request.
		tier := int64(1)
		if mapping, mErr := catalog.ReverseLookup(r.Context(), txQueries, gameID, listing.Category, listing.Subcategory, ""); mErr == nil {
			tier = economy.ComputeTier(mapping.BaseTier, nil)
		} else if !errors.Is(mErr, catalog.ErrNotFound) {
			http.Error(w, "failed to look up item tier", http.StatusInternalServerError)
			return
		}
		if _, err := txQueries.CreateCanonicalItem(r.Context(), db.CreateCanonicalItemParams{
			ID: uuid.NewString(), OwnerID: playerID, Category: listing.Category, Subcategory: listing.Subcategory,
			Tier: tier, StatsJson: "{}", Quantity: req.Quantity, OriginGame: gameID, OriginItemID: "shop:" + req.Subcategory, TagsJson: "[]",
			VouchedBy: auth.VouchedByVault,
		}); err != nil {
			http.Error(w, "failed to mint purchased item", http.StatusInternalServerError)
			return
		}
	default:
		http.Error(w, "failed to check for an existing stack", http.StatusInternalServerError)
		return
	}
	response := map[string]int64{"balance": newWallet.Balance}
	if err := key.record(r.Context(), txQueries, playerID, response); err != nil {
		http.Error(w, "failed to record request", http.StatusInternalServerError)
		return
	}
	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to commit purchase", http.StatusInternalServerError)
		return
	}
	writeJSON(w, response)
}
