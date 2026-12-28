package api

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/http"
	"slices"

	"github.com/alexedwards/scs/v2"
	"github.com/google/uuid"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/catalog"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/economy"
	"github.com/nate-griff/MMO-CPG/vault/internal/models"
)

type ItemsImportHandler struct {
	Sessions *scs.SessionManager
	Queries  *db.Queries
	DB       *sql.DB
}

type enchantment struct {
	ID    string `json:"id"`
	Level int64  `json:"level"`
}

type importItemRequest struct {
	NativeItemID      string        `json:"nativeItemId"`
	Quantity          int64         `json:"quantity"`
	CurrentDurability *int64        `json:"currentDurability,omitempty"`
	MaxDurability     *int64        `json:"maxDurability,omitempty"`
	Enchantments      []enchantment `json:"enchantments,omitempty"`
}

type importRejection struct {
	NativeItemID string `json:"nativeItemId"`
	Reason       string `json:"reason"`
}

// maxImportItems caps how many items a single import request's "items" array
// may contain (issue #110). InventoryScanner.scanForImport, on the mod side
// (adapters/minecraft/.../InventoryScanner.java), walks a vanilla Minecraft
// player's Inventory container -- 36 main-inventory slots plus 4 armor slots
// plus 1 offhand slot, 41 total, no ender chest per the Phase 1 design spec's
// stated scope -- so 41 is the real ceiling on how many distinct stacks one
// player could ever report importing at once. The mod today only ever calls
// this endpoint with a single-item batch (see ImportTab.java's own "why one
// HTTP call per stack" note), but the endpoint's contract is a general batch
// import, not "whatever the current mod happens to send," so this cap is
// sized to a genuine full-inventory request with a little headroom for a
// future batching client, rounding 41 up to 64: comfortably above any real
// import, and still cheap even at the cap since every item opens its own
// short-lived DB transaction (see importOne).
const maxImportItems = 64

// maxStoredEnchantLevel is the highest enchantment level Minecraft accepts.
const maxStoredEnchantLevel = 255

// importVerdict is Preview's answer for one item of the batch. Index is the
// item's position in the request, because two stacks can share a nativeItemId.
type importVerdict struct {
	Index        int    `json:"index"`
	NativeItemID string `json:"nativeItemId"`
	Accepted     bool   `json:"accepted"`
	Reason       string `json:"reason,omitempty"`
}

// Preview reports, for each item of an import batch, whether Import would
// accept it right now, and writes nothing (issue #118). An adapter removes a
// stack from the game before asking the vault to mint it, so it needs to know
// what will be refused while the stack still exists.
//
// The whole batch runs in one transaction that is always rolled back, so
// capacity and stacking add up across items exactly as a real import would.
// The answer is not a reservation: the vault can change before Import runs.
//
// This is a separate route rather than a flag on Import so that a newer
// adapter talking to an older vault gets a 404 instead of a real import.
func (h *ItemsImportHandler) Preview(w http.ResponseWriter, r *http.Request) {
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

	tx, err := h.DB.BeginTx(ctx, nil)
	if err != nil {
		log.Printf("preview import for player %s: %v", playerID, err)
		http.Error(w, "failed to preview import", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)

	results := make([]importVerdict, 0, len(req.Items))
	for i, item := range req.Items {
		verdict := importVerdict{Index: i, NativeItemID: item.NativeItemID}
		mapping, err := catalog.ForwardLookup(ctx, txQueries, req.GameID, item.NativeItemID)
		switch {
		case errors.Is(err, catalog.ErrNotFound):
			verdict.Reason = "unsupported item"
		case err != nil:
			log.Printf("preview import for player %s: looking up %q: %v", playerID, item.NativeItemID, err)
			http.Error(w, "failed to preview import", http.StatusInternalServerError)
			return
		case item.Quantity > economy.MaxTradeQuantity:
			verdict.Reason = "quantity too large"
		default:
			_, rejection, err := importOneTx(ctx, txQueries, caller, req.GameID, item, mapping, itemsStillInGame)
			if err != nil {
				log.Printf("preview import for player %s: %v", playerID, err)
				http.Error(w, "failed to preview import", http.StatusInternalServerError)
				return
			}
			if rejection != nil {
				verdict.Reason = rejection.Reason
			} else {
				verdict.Accepted = true
			}
		}
		results = append(results, verdict)
	}

	writeJSON(w, map[string]any{"results": results})
}

func (h *ItemsImportHandler) Import(w http.ResponseWriter, r *http.Request) {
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

	key, ok := readRequestKey(w, r, req)
	if !ok {
		return
	}
	if key != nil {
		h.importKeyed(w, r, key, caller, req.GameID, req.Items)
		return
	}

	imported := []models.CanonicalItem{}
	rejected := []importRejection{}

	for _, item := range req.Items {
		mapping, err := catalog.ForwardLookup(ctx, h.Queries, req.GameID, item.NativeItemID)
		if errors.Is(err, catalog.ErrNotFound) {
			rejected = append(rejected, importRejection{NativeItemID: item.NativeItemID, Reason: "unsupported item"})
			continue
		}
		// A database fault says nothing about the item, so it must not be
		// reported as a refusal the adapter would treat as final.
		if err != nil {
			log.Printf("import item for player %s: looking up %q: %v", playerID, item.NativeItemID, err)
			http.Error(w, "failed to import item", http.StatusInternalServerError)
			return
		}
		// Issue #64: a per-item quantity above economy.MaxTradeQuantity
		// degrades the same way an over-capacity vault does -- this item is
		// refused into the rejected list, the batch keeps going. No
		// transaction is opened for it, so it can never reach the stacking
		// add below. Checked here, before importOne, rather than inside it:
		// this check needs no DB access, so there's no reason to pay for a
		// transaction on an item that's rejected outright.
		if item.Quantity > economy.MaxTradeQuantity {
			rejected = append(rejected, importRejection{NativeItemID: item.NativeItemID, Reason: "quantity too large"})
			continue
		}

		canonicalItem, rejection, err := h.importOne(ctx, caller, req.GameID, item, mapping)
		if err != nil {
			// Global Constraint #4: fixed client-facing message, real error
			// logged server-side only -- importOne's errors wrap internal
			// detail (mint failures, driver errors) that shouldn't reach the
			// client, matching every other handler's error-handling
			// convention in this package.
			log.Printf("import item for player %s: %v", playerID, err)
			http.Error(w, "failed to import item", http.StatusInternalServerError)
			return
		}
		if rejection != nil {
			rejected = append(rejected, *rejection)
			continue
		}
		imported = append(imported, canonicalItem)
	}

	writeJSON(w, map[string]any{"imported": imported, "rejected": rejected})
}

// importKeyed is Import for a request that carries a key. The whole batch runs
// in one transaction with the record of the key, so a repeat finds either all
// of it done or none of it. A batch that imported nothing is not recorded.
func (h *ItemsImportHandler) importKeyed(
	w http.ResponseWriter, r *http.Request, key *requestKey,
	caller auth.Caller, gameID string, items []importItemRequest,
) {
	playerID := caller.PlayerID
	ctx := r.Context()
	fail := func(err error) {
		log.Printf("import items for player %s: %v", playerID, err)
		http.Error(w, "failed to import item", http.StatusInternalServerError)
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

	imported := []models.CanonicalItem{}
	rejected := []importRejection{}
	for _, item := range items {
		mapping, err := catalog.ForwardLookup(ctx, txQueries, gameID, item.NativeItemID)
		if errors.Is(err, catalog.ErrNotFound) {
			rejected = append(rejected, importRejection{NativeItemID: item.NativeItemID, Reason: "unsupported item"})
			continue
		}
		// As in Import: a database fault is not a refusal of the item.
		if err != nil {
			fail(err)
			return
		}
		if item.Quantity > economy.MaxTradeQuantity {
			rejected = append(rejected, importRejection{NativeItemID: item.NativeItemID, Reason: "quantity too large"})
			continue
		}
		canonicalItem, rejection, err := importOneTx(ctx, txQueries, caller, gameID, item, mapping)
		if err != nil {
			fail(err)
			return
		}
		if rejection != nil {
			rejected = append(rejected, *rejection)
			continue
		}
		imported = append(imported, canonicalItem)
	}

	response := map[string]any{"imported": imported, "rejected": rejected}
	if len(imported) > 0 {
		if err := key.record(ctx, txQueries, playerID, response); err != nil {
			fail(err)
			return
		}
		if err := tx.Commit(); err != nil {
			fail(err)
			return
		}
	}
	writeJSON(w, response)
}

// importOne runs importOneTx inside its own transaction, so that a concurrent
// request (or a later item in the same request) can never read a stale "under
// capacity" count that hasn't yet accounted for this item's insert. Every
// BeginTx in this process runs BEGIN IMMEDIATE (issue #86, dsnPragmas'
// _txlock=immediate in cmd/vault/main.go), which acquires SQLite's write lock
// at BeginTx itself, before any statement runs, so nothing can interleave
// inside this transaction. A rejected item is rolled back, not committed.
func (h *ItemsImportHandler) importOne(
	ctx context.Context,
	caller auth.Caller,
	gameID string,
	item importItemRequest,
	mapping db.GameItemMapping,
) (models.CanonicalItem, *importRejection, error) {
	tx, err := h.DB.BeginTx(ctx, nil)
	if err != nil {
		return models.CanonicalItem{}, nil, fmt.Errorf("failed to start transaction: %w", err)
	}
	defer tx.Rollback()

	canonicalItem, rejection, err := importOneTx(ctx, h.Queries.WithTx(tx), caller, gameID, item, mapping)
	if err != nil || rejection != nil {
		return models.CanonicalItem{}, rejection, err
	}
	if err := tx.Commit(); err != nil {
		return models.CanonicalItem{}, nil, fmt.Errorf("failed to commit import: %w", err)
	}
	return canonicalItem, nil, nil
}

// importOption changes how importOneTx treats one item.
type importOption int

// itemsStillInGame marks a call, such as a preview, made before the adapter has
// removed the items, so refusing them loses nothing.
const itemsStillInGame importOption = 1

// importOneTx stacks a single item onto a matching row, or else checks capacity
// and mints a new one, using the caller's transaction. It never commits: Import
// commits each item, and Preview rolls the whole batch back, so both get their
// verdicts from the same code. The one difference is itemsStillInGame.
func importOneTx(
	ctx context.Context,
	txQueries *db.Queries,
	caller auth.Caller,
	gameID string,
	item importItemRequest,
	mapping db.GameItemMapping,
	opts ...importOption,
) (models.CanonicalItem, *importRejection, error) {
	playerID, vouchedBy := caller.PlayerID, caller.VouchedBy()
	params, err := importedItemParams(playerID, gameID, item, mapping)
	if err != nil {
		return models.CanonicalItem{}, nil, err
	}

	// Only resources Minecraft itself treats as stackable can merge: any
	// native item with durability (mapping.MaxDurability set) is a tool,
	// weapon, or armor piece, and vanilla gives those a max stack size of 1
	// regardless of shape equality -- two "identical" swords are still two
	// distinct physical items.
	if !mapping.MaxDurability.Valid {
		existing, err := txQueries.GetStoredItemByOwnerAndShape(ctx, db.GetStoredItemByOwnerAndShapeParams{
			OwnerID: playerID, Category: mapping.Category, Subcategory: mapping.Subcategory,
			Tier: params.Tier, Material: mapping.Material, StatsJson: params.StatsJson, TagsJson: params.TagsJson,
			OriginGame: gameID,
			VouchedBy:  vouchedBy,
		})
		switch {
		case err == nil:
			// Defensive backstop for issue #64: the per-item MaxTradeQuantity
			// ceiling above should make this unreachable in practice (it
			// would take on the order of 2^63 imports of a maxed-out
			// quantity each to overflow from here), so a checked-add
			// overflow is treated as a genuine invariant violation -- logged
			// and 500'd via the returned error -- rather than a normal
			// rejection, and rather than the silent wrap to a negative
			// stored quantity that #64 originally reported.
			newQuantity, ok := economy.SafeAdd(existing.Quantity, params.Quantity)
			if !ok {
				return models.CanonicalItem{}, nil, fmt.Errorf("stacking import onto item %s would overflow quantity (existing=%d, adding=%d)", existing.ID, existing.Quantity, params.Quantity)
			}
			updated, err := txQueries.UpdateCanonicalItemQuantity(ctx, db.UpdateCanonicalItemQuantityParams{
				ID: existing.ID, Quantity: newQuantity,
			})
			if err != nil {
				return models.CanonicalItem{}, nil, fmt.Errorf("failed to stack imported item: %w", err)
			}
			canonicalItem, err := models.CanonicalItemFromDB(updated)
			if err != nil {
				return models.CanonicalItem{}, nil, fmt.Errorf("failed to convert stacked item: %w", err)
			}
			return canonicalItem, nil, nil
		case !errors.Is(err, sql.ErrNoRows):
			return models.CanonicalItem{}, nil, fmt.Errorf("failed to check for an existing stack: %w", err)
		}
		// sql.ErrNoRows: no matching Stored row yet, fall through to mint below.
	}

	// Only a new row takes a slot, so a full vault still accepts more of a
	// stack it already holds (handled above).
	used, err := txQueries.CountStoredItemsByOwner(ctx, playerID)
	if err != nil {
		return models.CanonicalItem{}, nil, fmt.Errorf("failed to check vault capacity: %w", err)
	}
	cap, err := txQueries.GetVaultCapacityByPlayerID(ctx, playerID)
	if err != nil {
		return models.CanonicalItem{}, nil, fmt.Errorf("failed to load vault capacity: %w", err)
	}
	full := !economy.HasCapacity(used, cap.Slots)
	// The stack a preview matched can be checked out before the import lands,
	// after the items have left the game. Refusing them then would lose them,
	// so the import makes one row past the limit. Later imports of the same
	// thing stack onto that row.
	if full && !mapping.MaxDurability.Valid && !slices.Contains(opts, itemsStillInGame) {
		checkedOut, err := txQueries.ListItemsByOwnerAndVaultState(ctx, db.ListItemsByOwnerAndVaultStateParams{
			OwnerID: playerID, VaultState: "CheckedOut",
		})
		if err != nil {
			return models.CanonicalItem{}, nil, fmt.Errorf("failed to check for a checked-out stack: %w", err)
		}
		// The same fields GetStoredItemByOwnerAndShape matches on.
		full = !slices.ContainsFunc(checkedOut, func(row db.CanonicalItem) bool {
			return row.Category == mapping.Category && row.Subcategory == mapping.Subcategory &&
				row.Tier == params.Tier && row.Material.String == mapping.Material.String &&
				row.StatsJson == params.StatsJson && row.TagsJson == params.TagsJson &&
				row.OriginGame == gameID && row.VouchedBy == vouchedBy
		})
	}
	if full {
		return models.CanonicalItem{}, &importRejection{NativeItemID: item.NativeItemID, Reason: "vault full"}, nil
	}

	params.VouchedBy = vouchedBy
	row, err := txQueries.CreateCanonicalItem(ctx, params)
	if err != nil {
		return models.CanonicalItem{}, nil, fmt.Errorf("failed to mint item: %w", err)
	}

	canonicalItem, err := models.CanonicalItemFromDB(row)
	if err != nil {
		return models.CanonicalItem{}, nil, fmt.Errorf("failed to convert minted item: %w", err)
	}
	return canonicalItem, nil, nil
}

// importedItemParams works out the vault row for one item reported by a game,
// with a new id.
func importedItemParams(
	playerID, gameID string, item importItemRequest, mapping db.GameItemMapping,
) (db.CreateCanonicalItemParams, error) {
	enchantLevels := make([]int64, len(item.Enchantments))
	for i, e := range item.Enchantments {
		enchantLevels[i] = e.Level
	}
	tier := economy.ComputeTier(mapping.BaseTier, enchantLevels)

	// Store the levels the item really has. The tier above is capped, but these
	// tags are what a claim rebuilds the item from, so capping them too would
	// strip enchantments on every round trip. The bound only rejects nonsense.
	tags := make([]string, len(item.Enchantments))
	for i, e := range item.Enchantments {
		tags[i] = fmt.Sprintf("enchant:%s:%d", e.ID, min(max(e.Level, 0), maxStoredEnchantLevel))
	}

	stats := models.Stats{}
	if item.CurrentDurability != nil && item.MaxDurability != nil && *item.MaxDurability > 0 {
		// Clamped to [0,1] like a heartbeat's report (applyLiveState): the
		// fraction goes back to the adapter as is when the item is claimed.
		durability := min(max(float64(*item.CurrentDurability)/float64(*item.MaxDurability), 0), 1)
		stats.Durability = &durability
	}
	statsJSON, err := json.Marshal(stats)
	if err != nil {
		return db.CreateCanonicalItemParams{}, fmt.Errorf("failed to encode item stats: %w", err)
	}
	tagsJSON, err := json.Marshal(tags)
	if err != nil {
		return db.CreateCanonicalItemParams{}, fmt.Errorf("failed to encode item tags: %w", err)
	}

	quantity := item.Quantity
	if quantity < 1 {
		quantity = 1
	}

	return db.CreateCanonicalItemParams{
		ID: uuid.NewString(), OwnerID: playerID, Category: mapping.Category, Subcategory: mapping.Subcategory,
		Tier: tier, Material: mapping.Material, StatsJson: string(statsJSON), Quantity: quantity,
		OriginGame: gameID, OriginItemID: item.NativeItemID, TagsJson: string(tagsJSON),
	}, nil
}
