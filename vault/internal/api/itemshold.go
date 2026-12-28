package api

import (
	"database/sql"
	"encoding/json"
	"fmt"
	"log"
	"net/http"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/catalog"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/economy"
	"github.com/nate-griff/MMO-CPG/vault/internal/models"
)

// maxHeldItems caps how many Locked items a player may have before Hold
// refuses more. Locked items use no vault slots, so nothing else bounds them.
const maxHeldItems = 64

// Hold records items that may or may not have left the game: the adapter told
// the game to remove them and could not confirm that it did. Each becomes a
// Locked item, which can't be used, sold or checked out, and an administrator
// returns or discards it (see AdminLockedItemsHandler). No coins are credited.
//
// A held item is always its own row and never joins a Stored stack. It is not
// checked against vault capacity, because refusing it would lose it.
//
// This is a separate route rather than a flag on Import so that a newer
// adapter talking to an older vault gets a 404 instead of a real import.
func (h *ItemsImportHandler) Hold(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	caller := auth.CallerFrom(r, h.Sessions)
	playerID := caller.PlayerID
	var req struct {
		GameID string              `json:"gameId"`
		Items  []importItemRequest `json:"items"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	if !allowGame(w, caller, req.GameID) {
		return
	}
	if len(req.Items) > maxImportItems {
		http.Error(w, fmt.Sprintf("too many items in one import request (max %d)", maxImportItems), http.StatusBadRequest)
		return
	}
	fail := func(err error) {
		log.Printf("hold items for player %s: %v", playerID, err)
		http.Error(w, "failed to hold item", http.StatusInternalServerError)
	}
	key, ok := readRequestKey(w, r, req)
	if !ok {
		return
	}

	tx, err := h.DB.BeginTx(ctx, nil)
	if err != nil {
		fail(err)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)
	if key.replay(ctx, w, txQueries, playerID) {
		return
	}

	owned, err := txQueries.ListItemsByOwner(ctx, playerID)
	if err != nil {
		fail(err)
		return
	}
	locked := 0
	for _, item := range owned {
		if item.VaultState == "Locked" {
			locked++
		}
	}

	held := []models.CanonicalItem{}
	rejected := []importRejection{}
	for _, item := range req.Items {
		reject := func(reason string) {
			rejected = append(rejected, importRejection{NativeItemID: item.NativeItemID, Reason: reason})
		}
		mapping, err := catalog.ForwardLookup(ctx, txQueries, req.GameID, item.NativeItemID)
		if err != nil {
			reject("unsupported item")
			continue
		}
		if item.Quantity > economy.MaxTradeQuantity {
			reject("quantity too large")
			continue
		}
		if locked+len(held) >= maxHeldItems {
			reject("too many locked items")
			continue
		}
		params, err := importedItemParams(playerID, req.GameID, item, mapping)
		if err != nil {
			fail(err)
			return
		}
		params.VouchedBy = caller.VouchedBy()
		// The same steps a checked-out item takes to become Locked, in one
		// transaction, so it is never visible as Stored.
		if _, err := txQueries.CreateCanonicalItem(ctx, params); err != nil {
			fail(err)
			return
		}
		if _, err := txQueries.UpdateCanonicalItemCheckedOut(ctx, db.UpdateCanonicalItemCheckedOutParams{
			ID: params.ID, GameID: sql.NullString{String: req.GameID, Valid: true},
		}); err != nil {
			fail(err)
			return
		}
		row, err := txQueries.MarkCanonicalItemLocked(ctx, params.ID)
		if err != nil {
			fail(err)
			return
		}
		heldItem, err := models.CanonicalItemFromDB(row)
		if err != nil {
			fail(err)
			return
		}
		held = append(held, heldItem)
	}
	response := map[string]any{"held": held, "rejected": rejected}
	// As for an import, only a request that changed something is remembered.
	if len(held) > 0 {
		if err := key.record(ctx, txQueries, playerID, response); err != nil {
			fail(err)
			return
		}
	}
	if err := tx.Commit(); err != nil {
		fail(err)
		return
	}
	for _, item := range held {
		log.Printf("holding item %s for player %s: its removal from %s was not confirmed", item.ID, playerID, req.GameID)
	}
	writeJSON(w, response)
}
