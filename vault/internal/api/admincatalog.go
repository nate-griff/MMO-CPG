package api

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"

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

// contentETag derives an ETag from the JSON a List handler is about to send.
// It needs no version column: the same rows always hash to the same value, so
// any committed change to them, by any route, changes the ETag. v must be in a
// deterministic order, which the ORDER BY on a per-game unique column gives
// both the catalog and the shop listing queries.
func contentETag(v any) (string, error) {
	body, err := json.Marshal(v)
	if err != nil {
		return "", err
	}
	sum := sha256.Sum256(body)
	return `"` + hex.EncodeToString(sum[:]) + `"`, nil
}

// ifMatchAllows reports whether a full-replace PUT may go ahead against
// content whose current ETag is current.
//
// A request without If-Match is allowed and overwrites whatever is stored, as
// every PUT did before this check existed. That keeps scripts and older
// dashboards working; the dashboard always sends the header, so two admins
// using it are protected from each other.
//
// Weak and strong forms compare equal here, unlike RFC 9110's strong
// comparison for If-Match: a compressing reverse proxy may rewrite "x" to
// W/"x" on the way out, and the hash still identifies the content exactly.
func ifMatchAllows(r *http.Request, current string) bool {
	header := strings.TrimSpace(strings.Join(r.Header.Values("If-Match"), ","))
	if header == "" || header == "*" {
		return true
	}
	for _, candidate := range strings.Split(header, ",") {
		if strings.TrimPrefix(strings.TrimSpace(candidate), "W/") == current {
			return true
		}
	}
	return false
}

// loadCatalog reads a game's catalog as the API represents it, along with its
// ETag. Replace passes its transaction's Queries, List the plain ones.
func loadCatalog(ctx context.Context, queries *db.Queries, gameID string) ([]gameItemMappingResponse, string, error) {
	rows, err := queries.ListGameItemMappings(ctx, gameID)
	if err != nil {
		return nil, "", err
	}
	resp := make([]gameItemMappingResponse, 0, len(rows))
	for _, row := range rows {
		resp = append(resp, toGameItemMappingResponse(row))
	}
	etag, err := contentETag(resp)
	if err != nil {
		return nil, "", err
	}
	return resp, etag, nil
}

func (h *AdminCatalogHandler) List(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	resp, etag, err := loadCatalog(r.Context(), h.Queries, gameID)
	if err != nil {
		http.Error(w, "failed to load catalog", http.StatusInternalServerError)
		return
	}
	w.Header().Set("ETag", etag)
	writeJSON(w, resp)
}

// Replace fully overwrites the catalog for a game: it deletes every existing
// mapping row and re-inserts the request body's rows. This touches a
// potentially large number of rows across a delete-then-bulk-insert
// sequence, so per Global Constraint #3 it runs inside a single transaction
// (mirroring wallet.go's PurchaseSlots) — without it, a failure partway
// through the insert loop would leave the catalog half-deleted.
//
// Because it replaces everything, a caller working from an old copy would
// silently undo someone else's edits (issue #112). A caller that sends the ETag
// it got from List as If-Match gets a 409 instead; see ifMatchAllows for what a
// missing header means. The comparison runs inside the write transaction, so
// nothing can change the catalog between the check and the replace. A
// successful response carries the new ETag for the caller's next save.
func (h *AdminCatalogHandler) Replace(w http.ResponseWriter, r *http.Request) {
	gameID := chi.URLParam(r, "gameId")
	var req []gameItemMappingResponse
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
	//
	// The duplicate checks mirror game_item_mappings' two unique indexes, which
	// would otherwise fail the insert with an unexplained 500.
	type reverseKey struct{ category, subcategory, material string }
	seenNativeIDs := make(map[string]struct{}, len(req))
	seenReverseKeys := make(map[reverseKey]struct{}, len(req))
	for _, m := range req {
		if strings.TrimSpace(m.NativeItemID) == "" || strings.TrimSpace(m.Category) == "" || strings.TrimSpace(m.Subcategory) == "" {
			http.Error(w, "nativeItemId, category and subcategory are required for every mapping", http.StatusBadRequest)
			return
		}
		if _, dup := seenNativeIDs[m.NativeItemID]; dup {
			http.Error(w, fmt.Sprintf("nativeItemId %q appears more than once", m.NativeItemID), http.StatusBadRequest)
			return
		}
		seenNativeIDs[m.NativeItemID] = struct{}{}
		key := reverseKey{m.Category, m.Subcategory, m.Material}
		if _, dup := seenReverseKeys[key]; dup {
			http.Error(w, fmt.Sprintf("%q has the same category, subcategory and material as another mapping", m.NativeItemID), http.StatusBadRequest)
			return
		}
		seenReverseKeys[key] = struct{}{}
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

	_, currentETag, err := loadCatalog(ctx, txQueries, gameID)
	if err != nil {
		http.Error(w, "failed to load existing catalog", http.StatusInternalServerError)
		return
	}
	if !ifMatchAllows(r, currentETag) {
		http.Error(w, "The item catalog was changed after you loaded it, so nothing was saved. Reload it and make your changes again.", http.StatusConflict)
		return
	}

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

	_, newETag, err := loadCatalog(ctx, txQueries, gameID)
	if err != nil {
		http.Error(w, "failed to load new catalog", http.StatusInternalServerError)
		return
	}

	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to commit catalog replace", http.StatusInternalServerError)
		return
	}

	w.Header().Set("ETag", newETag)
	w.WriteHeader(http.StatusOK)
}
