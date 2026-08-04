package api

import (
	"context"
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
	"github.com/nate-griff/MMO-CPG/vault/internal/models"
)

type SessionsHandler struct {
	Sessions *scs.SessionManager
	Queries  *db.Queries
	DB       *sql.DB
}

type eligibilityResult struct {
	ItemID   string `json:"itemId"`
	Eligible bool   `json:"eligible"`
	Reason   string `json:"reason,omitempty"`
}

// evaluateEligibility applies Architecture's ImportRule default: a category
// with no seeded rule row is denied, not allowed (see the spec's "ImportRule
// default clarified" note). rules must be one game's rules — the caller scopes
// them with ListImportRulesByGameID, and import_rules is UNIQUE(game_id,
// category), so at most one row here can match a given item.
func evaluateEligibility(item models.CanonicalItem, rules []db.ImportRule) eligibilityResult {
	for _, rule := range rules {
		if rule.Category != item.Category {
			continue
		}
		if rule.Allowed == 0 {
			return eligibilityResult{ItemID: item.ID, Eligible: false, Reason: "category not accepted"}
		}
		if rule.MaxTier.Valid && item.Tier > rule.MaxTier.Int64 {
			return eligibilityResult{ItemID: item.ID, Eligible: false, Reason: "tier too high"}
		}
		return eligibilityResult{ItemID: item.ID, Eligible: true}
	}
	// Fell through every rule without a category match: denied by default.
	return eligibilityResult{ItemID: item.ID, Eligible: false, Reason: "category not accepted"}
}

func (h *SessionsHandler) Eligibility(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	gameID := chi.URLParam(r, "gameId")
	playerID := h.Sessions.GetString(ctx, auth.SessionKeyPlayerID)

	storedRows, err := h.Queries.ListItemsByOwnerAndVaultState(ctx, db.ListItemsByOwnerAndVaultStateParams{OwnerID: playerID, VaultState: "Stored"})
	if err != nil {
		http.Error(w, "failed to load items", http.StatusInternalServerError)
		return
	}
	items, err := models.CanonicalItemsFromDB(storedRows)
	if err != nil {
		http.Error(w, "failed to convert items", http.StatusInternalServerError)
		return
	}
	rules, err := h.Queries.ListImportRulesByGameID(ctx, gameID)
	if err != nil {
		http.Error(w, "failed to load import rules", http.StatusInternalServerError)
		return
	}

	results := make([]eligibilityResult, 0, len(items))
	for _, item := range items {
		results = append(results, evaluateEligibility(item, rules))
	}
	writeJSON(w, results)
}

// Create checks items out of the vault and into a game. Everything from the
// first re-validation read through the last item flip runs inside one
// transaction on txQueries (never h.Queries), so no concurrent request can
// observe or mutate an item between the "is this still Stored and mine?" check
// and the write that claims it — the whole point being that one vault item can
// never end up live in a game while still being spendable from the vault.
func (h *SessionsHandler) Create(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	playerID := h.Sessions.GetString(ctx, auth.SessionKeyPlayerID)
	var req struct {
		GameID  string   `json:"gameId"`
		ItemIDs []string `json:"itemIds"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.GameID == "" || len(req.ItemIDs) == 0 {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	// A repeated id would be written twice into item_ids_json and spawned
	// twice by the adapter off a single vault row — reject rather than
	// silently collapse, since a client sending one is buggy either way.
	seen := make(map[string]struct{}, len(req.ItemIDs))
	for _, itemID := range req.ItemIDs {
		if _, dup := seen[itemID]; dup {
			http.Error(w, "duplicate item ids in request", http.StatusBadRequest)
			return
		}
		seen[itemID] = struct{}{}
	}

	tx, err := h.DB.BeginTx(ctx, nil)
	if err != nil {
		http.Error(w, "failed to start transaction", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)

	// Re-validate ownership + Stored state + eligibility server-side —
	// never trust that the client only submits what an earlier
	// /eligibility call showed it.
	rules, err := txQueries.ListImportRulesByGameID(ctx, req.GameID)
	if err != nil {
		http.Error(w, "failed to load import rules", http.StatusInternalServerError)
		return
	}
	for _, itemID := range req.ItemIDs {
		row, err := txQueries.GetCanonicalItemByID(ctx, itemID)
		if errors.Is(err, sql.ErrNoRows) {
			http.Error(w, "one or more items are not eligible", http.StatusBadRequest)
			return
		}
		if err != nil {
			http.Error(w, "failed to load item", http.StatusInternalServerError)
			return
		}
		if row.OwnerID != playerID || row.VaultState != "Stored" {
			http.Error(w, "one or more items are not eligible", http.StatusBadRequest)
			return
		}
		item, err := models.CanonicalItemFromDB(row)
		if err != nil {
			http.Error(w, "failed to convert item", http.StatusInternalServerError)
			return
		}
		if !evaluateEligibility(item, rules).Eligible {
			http.Error(w, "one or more items are not eligible", http.StatusBadRequest)
			return
		}
	}

	itemIDsJSON, err := json.Marshal(req.ItemIDs)
	if err != nil {
		http.Error(w, "failed to encode item ids", http.StatusInternalServerError)
		return
	}
	session, err := txQueries.CreateCheckoutSession(ctx, db.CreateCheckoutSessionParams{
		ID: uuid.NewString(), PlayerID: playerID, GameID: req.GameID, ItemIdsJson: string(itemIDsJSON),
	})
	if err != nil {
		http.Error(w, "failed to create session", http.StatusInternalServerError)
		return
	}
	for _, itemID := range req.ItemIDs {
		// UpdateCanonicalItemCheckedOut is a compare-and-swap on
		// vault_state = 'Stored'; sql.ErrNoRows here means the row stopped
		// being Stored after the check above, so fail the whole checkout
		// rather than commit a partial one.
		if _, err := txQueries.UpdateCanonicalItemCheckedOut(ctx, db.UpdateCanonicalItemCheckedOutParams{
			ID: itemID, GameID: sql.NullString{String: req.GameID, Valid: true}, SessionID: sql.NullString{String: session.ID, Valid: true},
		}); err != nil {
			http.Error(w, "failed to check out item", http.StatusInternalServerError)
			return
		}
	}
	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to commit checkout", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]string{"id": session.ID, "gameId": session.GameID, "status": session.Status})
}

type sessionItemResponse struct {
	Item               models.CanonicalItem `json:"item"`
	NativeItemID       string               `json:"nativeItemId"`
	DurabilityFraction *float64             `json:"durabilityFraction,omitempty"`
}

// loadSessionItems resolves each checked-out item back to the native item the
// adapter should spawn, via the reverse lookup on
// (game, category, subcategory, material).
func (h *SessionsHandler) loadSessionItems(ctx context.Context, session db.CheckoutSession) ([]sessionItemResponse, error) {
	var itemIDs []string
	if err := json.Unmarshal([]byte(session.ItemIdsJson), &itemIDs); err != nil {
		return nil, err
	}
	results := make([]sessionItemResponse, 0, len(itemIDs))
	for _, itemID := range itemIDs {
		row, err := h.Queries.GetCanonicalItemByID(ctx, itemID)
		if err != nil {
			return nil, err
		}
		item, err := models.CanonicalItemFromDB(row)
		if err != nil {
			return nil, err
		}
		mapping, err := catalog.ReverseLookup(ctx, h.Queries, session.GameID, item.Category, item.Subcategory, item.Material)
		if err != nil {
			return nil, err
		}
		results = append(results, sessionItemResponse{Item: item, NativeItemID: mapping.NativeItemID, DurabilityFraction: item.Stats.Durability})
	}
	return results, nil
}

func (h *SessionsHandler) Get(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	sessionID := chi.URLParam(r, "id")
	playerID := h.Sessions.GetString(ctx, auth.SessionKeyPlayerID)
	session, err := h.Queries.GetCheckoutSessionByID(ctx, sessionID)
	if err != nil {
		http.Error(w, "session not found", http.StatusNotFound)
		return
	}
	// No per-session token is issued (see the spec's deviation note), so this
	// owner check is the whole authorization story for session routes.
	if session.PlayerID != playerID {
		http.Error(w, "forbidden", http.StatusForbidden)
		return
	}
	items, err := h.loadSessionItems(ctx, session)
	if err != nil {
		http.Error(w, "failed to load session items", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]any{"id": session.ID, "gameId": session.GameID, "status": session.Status, "items": items})
}

func (h *SessionsHandler) Active(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	playerID := h.Sessions.GetString(ctx, auth.SessionKeyPlayerID)
	gameID := r.URL.Query().Get("gameId")
	session, err := h.Queries.GetActiveCheckoutSessionByPlayerAndGame(ctx, db.GetActiveCheckoutSessionByPlayerAndGameParams{PlayerID: playerID, GameID: gameID})
	if errors.Is(err, sql.ErrNoRows) {
		http.Error(w, "no active session", http.StatusNotFound)
		return
	}
	if err != nil {
		http.Error(w, "failed to load active session", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]string{"id": session.ID, "gameId": session.GameID, "status": session.Status})
}
