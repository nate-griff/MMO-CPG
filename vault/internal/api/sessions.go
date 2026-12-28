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
	"time"
	"unicode/utf8"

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

// evaluateEligibility decides whether item may be checked out into gameID.
//
// An item only goes back into the game it came from: coins are the only value
// that crosses between games.
//
// Otherwise it applies Architecture's ImportRule default: a category with no
// seeded rule row is denied, not allowed (see the spec's "ImportRule default
// clarified" note). rules must be gameID's rules — the caller scopes them with
// ListImportRulesByGameID, and import_rules is UNIQUE(game_id, category), so at
// most one row here can match a given item.
func evaluateEligibility(item models.CanonicalItem, gameID string, rules []db.ImportRule) eligibilityResult {
	refused := func(reason string) eligibilityResult {
		return eligibilityResult{ItemID: item.ID, Eligible: false, Reason: reason}
	}
	if item.OriginGame != gameID {
		return refused("from another game")
	}
	for _, rule := range rules {
		if rule.Category != item.Category {
			continue
		}
		if rule.Allowed == 0 {
			return refused("category not accepted")
		}
		if !subcategoryAccepted(rule, item.Subcategory) {
			return refused("subcategory not accepted")
		}
		if rule.MaxTier.Valid && item.Tier > rule.MaxTier.Int64 {
			return refused("tier too high")
		}
		return eligibilityResult{ItemID: item.ID, Eligible: true}
	}
	// Fell through every rule without a category match: denied by default.
	return refused("category not accepted")
}

// subcategoryAccepted applies a rule's subcategory allow and deny lists. A
// list that is not set restricts nothing. A list that is set but cannot be
// read denies, so that a bad row never widens what a game accepts.
func subcategoryAccepted(rule db.ImportRule, subcategory string) bool {
	listed := func(list sql.NullString) (found, ok bool) {
		var names []string
		if err := json.Unmarshal([]byte(list.String), &names); err != nil {
			log.Printf("import rule %s: unreadable subcategory list: %v", rule.ID, err)
			return false, false
		}
		return slices.Contains(names, subcategory), true
	}
	if rule.SubcategoryAllowlistJson.Valid {
		if found, ok := listed(rule.SubcategoryAllowlistJson); !ok || !found {
			return false
		}
	}
	if rule.SubcategoryDenylistJson.Valid {
		if found, ok := listed(rule.SubcategoryDenylistJson); !ok || found {
			return false
		}
	}
	return true
}

func (h *SessionsHandler) Eligibility(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	gameID := chi.URLParam(r, "gameId")
	caller := auth.CallerFrom(r, h.Sessions)
	playerID := caller.PlayerID
	if !allowGame(w, caller, gameID) {
		return
	}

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
		results = append(results, evaluateEligibility(item, gameID, rules))
	}
	writeJSON(w, results)
}

// writeActiveSessionConflict writes the 409 response both the pre-check read
// in Create and its post-INSERT fallback (below) use whenever an Active
// session for this (player, game) is what's actually blocking the request.
func writeActiveSessionConflict(w http.ResponseWriter, existingSessionID string) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(http.StatusConflict)
	writeJSON(w, map[string]string{"error": "active session already exists", "id": existingSessionID})
}

// writeSessionAbandonedConflict is Reconcile's 409 for a session Task 10's
// abandon sweep already flipped to Abandoned (Should-fix #4), when the report
// cannot be applied late (see Reconcile). Distinct from
// writeActiveSessionConflict's 409 above (a different endpoint, a different
// cause) and from a plain 404: the caller needs an unambiguous "this is
// unrecoverable, stop retrying" signal, not something indistinguishable from
// "no such session" or from the 200 an already-Reconciled session's replay
// gets.
func writeSessionAbandonedConflict(w http.ResponseWriter, sessionID string) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(http.StatusConflict)
	writeJSON(w, map[string]string{"error": "session was abandoned and can no longer be reconciled", "id": sessionID})
}

// Create checks items out of the vault and into a game. Everything from the
// first re-validation read through the last item flip runs inside one
// transaction on txQueries (never h.Queries), so no concurrent request can
// observe or mutate an item between the "is this still Stored and mine?" check
// and the write that claims it — the whole point being that one vault item can
// never end up live in a game while still being spendable from the vault.
//
// It also refuses to create a second Active session for the same (player,
// game) — see the active-session check below — because the mod only ever
// tracks the one session it thinks is active: an orphaned second session
// would go unheartbeated, get swept to Abandoned, and permanently Lock its
// items with no recovery path (issue #63).
func (h *SessionsHandler) Create(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	caller := auth.CallerFrom(r, h.Sessions)
	playerID := caller.PlayerID
	var req struct {
		GameID  string   `json:"gameId"`
		ItemIDs []string `json:"itemIds"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.GameID == "" || len(req.ItemIDs) == 0 {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	if !allowGame(w, caller, req.GameID) {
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
		if !evaluateEligibility(item, req.GameID, rules).Eligible {
			http.Error(w, "one or more items are not eligible", http.StatusBadRequest)
			return
		}
	}

	// Refuse a second Active session for the same (player, game) — issue #63.
	// This runs after the per-item re-validation loop above (not before) so
	// that resubmitting the same item selection into an already-Active
	// session still surfaces the loop's more specific 400 ("no longer
	// Stored") rather than being pre-empted by this check; that resubmit case
	// is explicitly not this bug's trigger. It runs on txQueries inside the
	// same transaction as the rest of Create, so it is consistent with
	// whatever this request itself is about to write, not a separate
	// pre-check outside the transaction that could race a concurrent Create.
	if existing, err := txQueries.GetActiveCheckoutSessionByPlayerAndGame(ctx, db.GetActiveCheckoutSessionByPlayerAndGameParams{
		PlayerID: playerID, GameID: req.GameID,
	}); err == nil {
		writeActiveSessionConflict(w, existing.ID)
		return
	} else if !errors.Is(err, sql.ErrNoRows) {
		http.Error(w, "failed to check for an existing active session", http.StatusInternalServerError)
		return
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
		// Release the write lock this transaction holds (via
		// _txlock=immediate) *now*, before the retry loop below, rather than
		// waiting for `defer tx.Rollback()` to fire when this function
		// eventually returns. The loop only ever reads via h.Queries (a
		// fresh autocommit connection, never txQueries) while it sleeps for
		// up to recheckBudget below, so it needs no open transaction of its
		// own -- and this one is already doomed: the INSERT it was built
		// around already failed, so there is nothing left in it worth
		// keeping open for. Leaving it open across the sleep would instead
		// hold SQLite's one write lock system-wide for up to 500ms on every
		// losing Create, blocking every other writer for the duration --
		// including TouchAdapterToken on every adapter-authenticated
		// request (db_pool_test.go proves this consequence directly). A
		// second, harmless no-op Rollback still fires from the deferred
		// call above when this function returns.
		_ = tx.Rollback()
		// Under MaxOpenConns > 1, a concurrent Create for the same (player,
		// game) can now reach this INSERT instead of being fully serialized
		// behind it (issue #80's fix). An earlier version of this fallback
		// only re-checked when err's SQLite error code matched a specific
		// candidate list (SQLITE_CONSTRAINT_UNIQUE, SQLITE_BUSY,
		// SQLITE_BUSY_SNAPSHOT — see sdd/issue-80-report.md's follow-up for
		// how those were derived). That proved fragile in practice: a CI run
		// on a different OS/scheduler hit this exact race via a code outside
		// that list, so the "candidate" gate is dropped — this now always
		// re-checks on any CreateCheckoutSession failure, unconditionally.
		//
		// That's safe regardless of why the INSERT failed: the re-check runs
		// on h.Queries (a fresh autocommit read against current committed
		// state, not txQueries — this transaction was already rolled back
		// above, immediately on this INSERT failing) and only returns a 409
		// if a real, currently-Active session for this exact (player, game) is
		// actually found. An unrelated failure (disk error, a genuinely
		// different bug) would find no such session here and correctly fall
		// through to the generic 500 below, exactly as before.
		//
		// Dropping the error-code gate (above) fixed one CI failure but not
		// the next: this loop is the third attempt, and a different kind of
		// fix from the first two. Both earlier versions assumed that by the
		// time this transaction's INSERT has definitely failed, the winning
		// transaction's COMMIT is already durable and visible to a fresh
		// read. Nothing actually guarantees that ordering: the loser's INSERT
		// failing and the winner's Commit finishing are two independent
		// operations on two different goroutines/connections, and neither
		// this handler nor Go's scheduler promises the winner finishes first
		// just because it started first. A single re-check can therefore
		// race the winner's own commit and see nothing, even though the
		// winner is (from the caller's perspective) definitely going to
		// succeed.
		//
		// A first version of this loop retried on a fixed attempt count (25
		// attempts, 2ms apart -- ~50ms total). Real CI evidence showed that
		// still wasn't always enough: TestConcurrentCreateForSameGameNeverReturns500
		// drives two full, real HTTP requests through the whole Create
		// handler body (item re-validation, eligibility, the active-session
		// pre-check) before either ever reaches this INSERT -- not a bare
		// INSERT-vs-INSERT race -- so under CI's scheduling the gap between
		// "my INSERT just failed" and "the winner's entire request has
		// actually committed" can exceed a few tens of milliseconds.
		// Retrying on a wall-clock budget (rather than a fixed attempt count
		// assuming uniform per-attempt latency) keeps the common case just
		// as fast -- most races resolve in well under a millisecond -- while
		// giving a slow CI scheduler realistic room to land the winner's
		// commit before this gives up.
		//
		// issue #86 update: cmd/vault's dsnPragmas now sets _txlock=immediate,
		// so every BeginTx (including this one) acquires SQLite's write lock
		// at BeginTx itself rather than at this INSERT. That changes what
		// "the loser" of this race actually experiences: the loser's own
		// BeginTx now blocks (subject to busy_timeout) until the winner's
		// entire transaction -- including Commit -- finishes, so by the time
		// the loser gets past BeginTx, the winner's row is already durable
		// and visible. In practice that means the loser now resolves via the
		// active-session pre-check above (a clean 409) before it can ever
		// reach this INSERT, for this specific (player, game) collision --
		// confirmed empirically in sdd/issue-86-report.md by reasoning about
		// and directly testing BEGIN IMMEDIATE's blocking behavior, not
		// assumed. This loop is left in place regardless: it is a generic
		// "whatever caused the INSERT to fail, re-check before giving up"
		// safety net, not specific to the race that originally motivated it,
		// and still covers a genuinely different failure (e.g. busy_timeout
		// exhausted for an unrelated reason, or a real DB error) the same way
		// it always did. See sdd/issue-86-report.md for the full
		// investigation, including a newly-surfaced edge case this change
		// does *not* cover: if a losing BeginTx itself exhausts busy_timeout
		// (a slow winner holding the lock past 5s), that fails at the
		// "failed to start transaction" branch above, before this fallback
		// ever runs -- out of scope to fix here, flagged for follow-up.
		const (
			recheckBudget     = 500 * time.Millisecond
			recheckMaxBackoff = 32 * time.Millisecond
		)
		var existing db.CheckoutSession
		var findErr error
		deadline := time.Now().Add(recheckBudget)
		for backoff := time.Millisecond; ; backoff = min(backoff*2, recheckMaxBackoff) {
			existing, findErr = h.Queries.GetActiveCheckoutSessionByPlayerAndGame(ctx, db.GetActiveCheckoutSessionByPlayerAndGameParams{
				PlayerID: playerID, GameID: req.GameID,
			})
			if findErr == nil {
				writeActiveSessionConflict(w, existing.ID)
				return
			}
			if !errors.Is(findErr, sql.ErrNoRows) {
				// Not "no session yet" — a genuinely different failure
				// (e.g. the DB is unreachable). Retrying that is pointless,
				// so stop immediately rather than spending the rest of the
				// budget on a failure retrying cannot fix.
				break
			}
			if time.Now().After(deadline) {
				break
			}
			time.Sleep(backoff)
		}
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
//
// A ReverseLookup miss is skipped rather than failing the whole call: the
// catalog mapping for one item's shape can go missing after the item was
// checked out (an admin edits game_item_mappings via AdminCatalogHandler's
// Replace, which deletes and re-inserts every mapping for a game), and there
// is no reason one unmapped item should make an otherwise-claimable session
// unreachable through the API. GetCanonicalItemByID and CanonicalItemFromDB
// failures still abort the whole call -- those mean the item row itself is
// missing or its stored JSON is malformed, which is a real integrity problem
// rather than an ordinary "this game's catalog doesn't cover this item"
// mismatch, and papering over it here would hide a bug instead of a known
// operational gap. The one exception is a missing row in a session that is no
// longer Active, which is ordinary: see below.
func (h *SessionsHandler) loadSessionItems(ctx context.Context, session db.CheckoutSession) ([]sessionItemResponse, error) {
	itemIDs, err := parseSessionItemIDs(session)
	if err != nil {
		return nil, err
	}
	results := make([]sessionItemResponse, 0, len(itemIDs))
	for _, itemID := range itemIDs {
		row, err := h.Queries.GetCanonicalItemByID(ctx, itemID)
		if errors.Is(err, sql.ErrNoRows) && session.Status != "Active" {
			// The session is over, so the item was the player's to sell, and
			// selling a whole stack deletes its row.
			continue
		}
		if err != nil {
			return nil, err
		}
		item, err := models.CanonicalItemFromDB(row)
		if err != nil {
			return nil, err
		}
		mapping, err := catalog.ReverseLookup(ctx, h.Queries, session.GameID, item.Category, item.Subcategory, item.Material)
		if err != nil {
			log.Printf("session %s: no catalog mapping for item %s (%s/%s/%s), omitting from response: %v",
				session.ID, item.ID, item.Category, item.Subcategory, item.Material, err)
			continue
		}
		results = append(results, sessionItemResponse{Item: item, NativeItemID: mapping.NativeItemID, DurabilityFraction: item.Stats.Durability})
	}
	return results, nil
}

func (h *SessionsHandler) Get(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	sessionID := chi.URLParam(r, "id")
	caller := auth.CallerFrom(r, h.Sessions)
	playerID := caller.PlayerID
	session, err := h.Queries.GetCheckoutSessionByID(ctx, sessionID)
	if err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			http.Error(w, "session not found", http.StatusNotFound)
			return
		}
		http.Error(w, "failed to load session", http.StatusInternalServerError)
		return
	}
	// No per-session token is issued (see the spec's deviation note), so this
	// owner check and the game check below are the whole authorization story
	// for session routes.
	if session.PlayerID != playerID {
		http.Error(w, "forbidden", http.StatusForbidden)
		return
	}
	if !allowGame(w, caller, session.GameID) {
		return
	}
	items, err := h.loadSessionItems(ctx, session)
	if err != nil {
		http.Error(w, "failed to load session items", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]any{"id": session.ID, "gameId": session.GameID, "status": session.Status, "items": items})
}

// liveItemState is one item's state as observed in-game, reported
// periodically by the adapter (heartbeat) and finally at logout (reconcile).
// Durability and Quantity are pointers so an omitted field means "unchanged"
// rather than zero — a heartbeat that forgot to send quantity must not empty
// the stack.
type liveItemState struct {
	ItemID     string   `json:"itemId"`
	Durability *float64 `json:"durability,omitempty"`
	Quantity   *int64   `json:"quantity,omitempty"`
	// Unconfirmed, on reconcile, says the adapter sent this item into the game
	// and could not tell whether it arrived. The item is Locked for an
	// administrator to settle, whatever Quantity says.
	Unconfirmed bool `json:"unconfirmed,omitempty"`
}

// errItemNotInSession and errDuplicateSessionItem are client errors (400).
// Any other error out of validateSessionItemStates is us failing to parse our
// own item_ids_json column, which is a 500.
var (
	errItemNotInSession     = errors.New("one or more items are not part of this session")
	errDuplicateSessionItem = errors.New("duplicate item ids in request")
)

// parseSessionItemIDs decodes item_ids_json into the exact set of item ids the
// vault itself recorded at checkout time, after Create had already verified
// every one of them was Stored and owned by this player. It is both the
// membership allow-list for client-supplied ids and the coverage list
// Reconcile must close out, so every caller reads it from this one place.
// A failure here is us failing to parse our own column, never a client error.
func parseSessionItemIDs(session db.CheckoutSession) ([]string, error) {
	var itemIDs []string
	if err := json.Unmarshal([]byte(session.ItemIdsJson), &itemIDs); err != nil {
		return nil, fmt.Errorf("parsing item_ids_json for session %s: %w", session.ID, err)
	}
	return itemIDs, nil
}

// validateSessionItemStates is the authorization gate on heartbeat/reconcile
// request bodies. Owning an Active session says nothing about *which* item
// rows the caller may write through it, and the item ids arrive from the
// client, so each one is checked against item_ids_json — the exact set the
// vault itself recorded at checkout time, after Create had already verified
// every one of them was Stored and owned by this player. Without this, any
// authenticated player holding any active session could name another player's
// item id and have the vault overwrite its stats/quantity (heartbeat) or free
// it out of CheckedOut (reconcile).
//
// Validation is all-or-nothing and deliberately runs to completion before any
// write, matching Create's "one or more items are not eligible" behaviour: a
// body with one bad id must change nothing at all, rather than applying the
// prefix of the list that happened to be valid.
//
// A subset of the session's items is fine — the adapter only needs to report
// items whose state changed — so this checks membership, never coverage.
func validateSessionItemStates(session db.CheckoutSession, states []liveItemState) error {
	sessionItemIDs, err := parseSessionItemIDs(session)
	if err != nil {
		return err
	}
	checkedOut := make(map[string]struct{}, len(sessionItemIDs))
	for _, itemID := range sessionItemIDs {
		checkedOut[itemID] = struct{}{}
	}
	seen := make(map[string]struct{}, len(states))
	for _, state := range states {
		if _, ok := checkedOut[state.ItemID]; !ok {
			return errItemNotInSession
		}
		// One id twice means two conflicting final states for one row (and on
		// reconcile the second flip would hit the CheckedOut compare-and-swap
		// on a row the first already freed) — reject, as Create does.
		if _, dup := seen[state.ItemID]; dup {
			return errDuplicateSessionItem
		}
		seen[state.ItemID] = struct{}{}
	}
	return nil
}

// confirmedStates leaves out the items the adapter could not account for, so
// that nothing it reports about them changes what an administrator later
// returns or discards.
func confirmedStates(states []liveItemState) []liveItemState {
	confirmed := make([]liveItemState, 0, len(states))
	for _, state := range states {
		if !state.Unconfirmed {
			confirmed = append(confirmed, state)
		}
	}
	return confirmed
}

// applyLiveState writes the reported per-item state onto the canonical rows.
// q must be the caller's transaction-scoped *db.Queries: the read-modify-write
// of stats_json has to see, and hold, a consistent view. Only items present in
// states are touched.
//
// Callers must have run validateSessionItemStates first — this trusts its ids.
func applyLiveState(ctx context.Context, q *db.Queries, states []liveItemState) error {
	for _, state := range states {
		row, err := q.GetCanonicalItemByID(ctx, state.ItemID)
		if err != nil {
			return err
		}
		item, err := models.CanonicalItemFromDB(row)
		if err != nil {
			return err
		}
		if state.Durability != nil {
			// A fraction outside [0,1] is meaningless and flows straight to
			// the mod's claim path as DurabilityFraction (see
			// sessionItemResponse below), so clamp a client-reported value
			// into range rather than trust or reject it outright -- an
			// honest client racing a concurrent heartbeat can legitimately
			// send a stale-but-otherwise-fine report, and clamping keeps
			// that from failing the whole request over one field.
			durability := *state.Durability
			if durability < 0 {
				durability = 0
			} else if durability > 1 {
				durability = 1
			}
			// Wear only goes one way: a report never raises what is stored. As
			// with quantity below, an item repaired in game comes back as worn
			// as it was last recorded.
			if current := item.Stats.Durability; current != nil {
				durability = min(durability, *current)
			}
			item.Stats.Durability = &durability
		}
		// item.Quantity here is the row's *current* quantity, read via
		// GetCanonicalItemByID above before this iteration writes anything --
		// the right upper bound, because a heartbeat/reconcile reports how
		// much of an item survived gameplay, so it can only decrease or stay
		// the same, never exceed what the vault already has on record for it
		// (itself already decremented by however many prior heartbeats
		// already landed). There is no separate "originally checked out"
		// figure to track: the current row value already is that bound.
		quantity := item.Quantity
		if state.Quantity != nil {
			quantity = *state.Quantity
			if quantity < 0 {
				quantity = 0
			} else if quantity > item.Quantity {
				quantity = item.Quantity
			}
		}
		statsJSON, err := json.Marshal(item.Stats)
		if err != nil {
			return err
		}
		// UpdateCanonicalItemLiveState is a compare-and-swap on
		// vault_state = 'CheckedOut'; sql.ErrNoRows means the row stopped
		// being live in a game underneath us.
		if _, err := q.UpdateCanonicalItemLiveState(ctx, db.UpdateCanonicalItemLiveStateParams{
			ID: state.ItemID, StatsJson: string(statsJSON), Quantity: quantity,
		}); err != nil {
			return err
		}
	}
	return nil
}

// returnedVaultState is the state a session item goes home in. An item whose
// recorded quantity has reached 0 was used up, whether that was reported just
// now or by an earlier heartbeat, and storing it would leave an empty row
// taking up a vault slot. Call it after applyLiveState, on the same q.
func returnedVaultState(ctx context.Context, q *db.Queries, itemID string) (string, error) {
	row, err := q.GetCanonicalItemByID(ctx, itemID)
	if err != nil {
		return "", err
	}
	if row.Quantity <= 0 {
		return "Consumed", nil
	}
	return "Stored", nil
}

// reopenLockedItems puts the items of an Abandoned session that are still Locked
// for it back to CheckedOut and returns their ids. q must be a transaction that
// goes on to settle every one of them. Items an administrator has already
// settled are left out.
func reopenLockedItems(ctx context.Context, q *db.Queries, sessionID string, itemIDs []string) ([]string, error) {
	reopened := make([]string, 0, len(itemIDs))
	for _, itemID := range itemIDs {
		_, err := q.ReopenLockedSessionItem(ctx, db.ReopenLockedSessionItemParams{
			ID: itemID, SessionID: sql.NullString{String: sessionID, Valid: true},
		})
		if errors.Is(err, sql.ErrNoRows) {
			continue
		}
		if err != nil {
			return nil, err
		}
		reopened = append(reopened, itemID)
	}
	return reopened, nil
}

// statesForItems keeps only the reported states of the given items.
func statesForItems(states []liveItemState, itemIDs []string) []liveItemState {
	wanted := make(map[string]struct{}, len(itemIDs))
	for _, itemID := range itemIDs {
		wanted[itemID] = struct{}{}
	}
	kept := make([]liveItemState, 0, len(states))
	for _, state := range states {
		if _, ok := wanted[state.ItemID]; ok {
			kept = append(kept, state)
		}
	}
	return kept
}

// errSessionNotActiveOrNotOwned is requireOwnedActiveSession's sentinel for
// "the session row exists but isn't this player's, or isn't Active" -- kept
// distinct from a bare errors.New so callers can tell it apart from a real
// GetCheckoutSessionByID driver failure with errors.Is, the same way they
// already distinguish sql.ErrNoRows from everything else. Unlike Get, this
// path folds "not owned" into the same 404 as "not found" rather than a 403:
// no per-session token is issued (see the spec's deviation note), and
// heartbeat has no separate ownership-vs-existence distinction to report
// here. (Reconcile follows the identical not-owned-folds-to-404 convention,
// but resolves its session itself rather than through this helper -- see
// Should-fix #4 in its doc comment -- because it needs a three-way
// Active/Reconciled/Abandoned split this helper's plain Active-or-not check
// can't express.)
var errSessionNotActiveOrNotOwned = errors.New("not an active session owned by this player")

// requireOwnedActiveSession resolves the {id} URL param to a session the
// authenticated caller owns and that is still Active. q lets the caller run
// this inside its own transaction, so the status check and the writes it
// gates can't be split by a concurrent abandon sweep. Heartbeat and Claim use
// it: they only ever need to tell "Active" apart from "anything else".
//
// The GetCheckoutSessionByID error is returned unwrapped so a caller can
// still distinguish sql.ErrNoRows (genuinely no such session -- 404) from
// any other error (a real driver/DB failure -- 500), matching this file's
// existing convention elsewhere for the same distinction (e.g. Create's
// active-session pre-check). errSessionNotActiveOrNotOwned is a separate,
// deliberately-not-sql.ErrNoRows sentinel for the ownership/status check
// below, which callers fold into the same 404 as errors.Is(err,
// sql.ErrNoRows) since both mean "there is no active session here for this
// player to use."
func (h *SessionsHandler) requireOwnedActiveSession(r *http.Request, q *db.Queries) (db.CheckoutSession, error) {
	sessionID := chi.URLParam(r, "id")
	playerID := auth.PlayerID(r, h.Sessions)
	session, err := q.GetCheckoutSessionByID(r.Context(), sessionID)
	if err != nil {
		return db.CheckoutSession{}, err
	}
	if session.PlayerID != playerID || session.Status != "Active" {
		return db.CheckoutSession{}, errSessionNotActiveOrNotOwned
	}
	return session, nil
}

// writeSessionStateError maps the shared failure modes of Heartbeat/Reconcile
// onto status codes.
func writeSessionStateError(w http.ResponseWriter, err error, msg string) {
	if errors.Is(err, sql.ErrNoRows) {
		http.Error(w, "one or more items are no longer checked out", http.StatusConflict)
		return
	}
	http.Error(w, msg, http.StatusInternalServerError)
}

// Heartbeat records the adapter's periodic liveness ping together with the
// current state of the items it holds, so a crash loses at most one interval
// of progress instead of the whole session.
//
// Both writes — the canonical_items rows and checkout_sessions.last_heartbeat_at
// — run inside one transaction (Global Constraint #3). Task 10's abandon sweep
// decides whether a session died from last_heartbeat_at, so a heartbeat that
// updated items but not the timestamp would leave a live session looking
// abandoned (items force-Locked), and the reverse would keep a dead session
// looking healthy forever.
//
// Once a session is claimed, only the claiming client's reports change its
// items. A heartbeat with another claimId is refused with a 409. One with no
// claimId still keeps the session alive, because adapters that predate this
// field send none for sessions they do hold, but its items are ignored: they
// could only lower what the vault has on record, and the claiming client's final
// report settles them anyway. An unclaimed session ignores claimId.
func (h *SessionsHandler) Heartbeat(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	var req struct {
		Items   []liveItemState `json:"items"`
		ClaimID string          `json:"claimId"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	states := req.Items

	tx, err := h.DB.BeginTx(ctx, nil)
	if err != nil {
		http.Error(w, "failed to start transaction", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)

	session, err := h.requireOwnedActiveSession(r, txQueries)
	if err != nil {
		if errors.Is(err, sql.ErrNoRows) || errors.Is(err, errSessionNotActiveOrNotOwned) {
			http.Error(w, "session not found or not active", http.StatusNotFound)
			return
		}
		http.Error(w, "failed to load session", http.StatusInternalServerError)
		return
	}
	if !allowGame(w, auth.CallerFrom(r, h.Sessions), session.GameID) {
		return
	}
	if err := validateSessionItemStates(session, states); err != nil {
		if errors.Is(err, errItemNotInSession) || errors.Is(err, errDuplicateSessionItem) {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		http.Error(w, "failed to read session items", http.StatusInternalServerError)
		return
	}
	if session.ClaimID.Valid && session.ClaimID.String != req.ClaimID {
		if req.ClaimID != "" {
			http.Error(w, sessionClaimedMessage, http.StatusConflict)
			return
		}
		states = nil
	}
	if err := applyLiveState(ctx, txQueries, states); err != nil {
		writeSessionStateError(w, err, "failed to apply item state")
		return
	}
	if err := txQueries.UpdateCheckoutSessionHeartbeat(ctx, session.ID); err != nil {
		http.Error(w, "failed to record heartbeat", http.StatusInternalServerError)
		return
	}
	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to commit heartbeat", http.StatusInternalServerError)
		return
	}
	w.WriteHeader(http.StatusOK)
}

// maxClaimIDLength is counted in characters, not bytes. Adapters are expected
// to send something like a random UUID (36).
const maxClaimIDLength = 64

// sessionClaimedMessage is the plain-text 409 body for Claim, Heartbeat and
// Reconcile when a different client holds the session.
const sessionClaimedMessage = "session was claimed by another game client"

// Claim makes the calling game client the only one allowed to hand out and
// reconcile this session's items. An adapter must claim before it gives the
// player the first item. The claimId is the client's own random value: two
// windows on one account share a player identity, so ownership alone cannot
// tell them apart.
//
// The compare-and-swap in ClaimCheckoutSession is the decision; the read after
// a miss only works out which error to report.
func (h *SessionsHandler) Claim(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	var req struct {
		ClaimID string `json:"claimId"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.ClaimID == "" || utf8.RuneCountInString(req.ClaimID) > maxClaimIDLength {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}

	tx, err := h.DB.BeginTx(ctx, nil)
	if err != nil {
		http.Error(w, "failed to start transaction", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)

	caller := auth.CallerFrom(r, h.Sessions)
	session, err := txQueries.ClaimCheckoutSession(ctx, db.ClaimCheckoutSessionParams{
		ClaimID:  sql.NullString{String: req.ClaimID, Valid: true},
		ID:       chi.URLParam(r, "id"),
		PlayerID: caller.PlayerID,
	})
	if errors.Is(err, sql.ErrNoRows) {
		session, err := h.requireOwnedActiveSession(r, txQueries)
		switch {
		case err == nil:
			// Ours and Active, so the claim_id is what didn't match.
			if allowGame(w, caller, session.GameID) {
				http.Error(w, sessionClaimedMessage, http.StatusConflict)
			}
		case errors.Is(err, sql.ErrNoRows) || errors.Is(err, errSessionNotActiveOrNotOwned):
			http.Error(w, "session not found or not active", http.StatusNotFound)
		default:
			http.Error(w, "failed to load session", http.StatusInternalServerError)
		}
		return
	}
	if err != nil {
		http.Error(w, "failed to claim session", http.StatusInternalServerError)
		return
	}
	// The deferred rollback undoes the claim of a session of another game.
	if !allowGame(w, caller, session.GameID) {
		return
	}
	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to commit claim", http.StatusInternalServerError)
		return
	}
	// The body is what tells the mod that this vault really locked the
	// session. A vault without this route answers 200 with its web page.
	writeJSON(w, map[string]bool{"claimed": true})
}

// Reconcile closes a session on clean logout: it applies the final reported
// state, returns those items to the vault as Stored (or Consumed when the game
// used them up), and marks the session Reconciled.
//
// The request body reports only the items whose state changed, so it is a
// subset of the session (see validateSessionItemStates). Reconcile therefore
// closes out *every* id in item_ids_json, not just the reported ones:
// finalising only the reported subset while still flipping the session to
// Reconciled would leave the rest CheckedOut with nothing left to free them —
// Task 10's abandon sweep only looks at Active sessions, and the admin
// tooling only at Locked items. Un-reported items keep whatever state the last
// heartbeat wrote (heartbeats keep canonical_items current continuously) and
// simply go back to Stored — or Consumed if a heartbeat already recorded that
// nothing is left of them (see returnedVaultState). An item the mod never
// reported as used up is never Consumed.
//
// Every write — one canonical_items row per session item, plus the session
// row — runs inside one transaction (Global Constraint #3). A partial failure
// here is exactly the dupe/loss hazard this endpoint exists to prevent: items
// freed back to Stored while the session stayed Active would leave them
// simultaneously spendable from the vault and still live in the game, and
// items left CheckedOut under a Reconciled session would be stranded (Task
// 10's sweep only looks at Active sessions).
//
// Should-fix #4: unlike Heartbeat (which only ever needs to tell "Active"
// apart from "anything else", via requireOwnedActiveSession), Reconcile does
// not use that helper — it resolves the session itself below so it can map
// Active/Reconciled/Abandoned to three different answers instead of
// folding all three into one 404. That distinction matters because a lost
// response makes a client retry: the mod's own request timeout and this
// server's write timeout are both 10s (see cmd/vault/main.go's
// httpWriteTimeout comment), so a reconcile that actually committed just
// before either fires can have its response lost while the write still
// landed. Folding "already reconciled" into the same 404 as "never existed"
// left that retry permanently unable to observe the success it caused —
// worse still since #88's tracker persists warnings across restarts. An
// Abandoned session gets its own distinct 409 rather than either the 200 or the
// ambiguous 404, unless its report is only late (next paragraph).
//
// A client that claimed the session may have lost contact for long enough that
// the abandon sweep Locked its items. Its report is still the best account of
// what happened to them, so it is applied to every item that is still Locked for
// this session. Items an administrator has settled in the meantime are never
// touched, and if none is left Locked the answer is the 409. The session then
// becomes Reconciled, so a late report is applied at most once.
//
// An item reported as unconfirmed is Locked instead: the adapter sent it into
// the game and never saw it arrive, so returning it could duplicate it.
//
// A session claimed through Claim can only be reconciled by the client that
// claimed it (matching claimId): anyone else's "return everything" would put
// items back in the vault while the claiming client is still handing them out.
// A session nobody claimed ignores claimId entirely, so adapters that predate
// claims keep working.
func (h *SessionsHandler) Reconcile(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	var req struct {
		Items   []liveItemState `json:"items"`
		ClaimID string          `json:"claimId"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	states := req.Items

	tx, err := h.DB.BeginTx(ctx, nil)
	if err != nil {
		http.Error(w, "failed to start transaction", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)

	sessionID := chi.URLParam(r, "id")
	caller := auth.CallerFrom(r, h.Sessions)
	playerID := caller.PlayerID
	session, err := txQueries.GetCheckoutSessionByID(ctx, sessionID)
	if err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			http.Error(w, "session not found", http.StatusNotFound)
			return
		}
		http.Error(w, "failed to load session", http.StatusInternalServerError)
		return
	}
	if session.PlayerID != playerID {
		// Folded into the same 404 as "no such session": no per-session
		// token is issued (see the spec's deviation note), so this is the
		// whole authorization story for this route, matching Get/Heartbeat's
		// existing refusal to confirm another player's session id even
		// exists.
		http.Error(w, "session not found", http.StatusNotFound)
		return
	}
	if !allowGame(w, caller, session.GameID) {
		return
	}
	late := false
	// An explicit, total switch (not nested conditionals) mapping every
	// status this column ever holds (see queries.sql: only 'Active',
	// 'Reconciled', and 'Abandoned' are ever written) to its own response.
	switch session.Status {
	case "Active":
		// Fall through to the normal write path below.
	case "Reconciled":
		w.WriteHeader(http.StatusOK)
		return
	case "Abandoned":
		if !session.ClaimID.Valid || session.ClaimID.String != req.ClaimID {
			writeSessionAbandonedConflict(w, session.ID)
			return
		}
		late = true
	default:
		// Unreachable given the write sites above, but a total switch still
		// needs a default; folding it into the same 404 as "no such session"
		// is the conservative choice if that ever stops being true.
		http.Error(w, "session not found", http.StatusNotFound)
		return
	}
	if session.ClaimID.Valid && session.ClaimID.String != req.ClaimID {
		http.Error(w, sessionClaimedMessage, http.StatusConflict)
		return
	}
	if err := validateSessionItemStates(session, states); err != nil {
		if errors.Is(err, errItemNotInSession) || errors.Is(err, errDuplicateSessionItem) {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		http.Error(w, "failed to read session items", http.StatusInternalServerError)
		return
	}
	sessionItemIDs, err := parseSessionItemIDs(session)
	if err != nil {
		http.Error(w, "failed to read session items", http.StatusInternalServerError)
		return
	}
	if late {
		sessionItemIDs, err = reopenLockedItems(ctx, txQueries, session.ID, sessionItemIDs)
		if err != nil {
			http.Error(w, "failed to reopen session items", http.StatusInternalServerError)
			return
		}
		if len(sessionItemIDs) == 0 {
			writeSessionAbandonedConflict(w, session.ID)
			return
		}
		states = statesForItems(states, sessionItemIDs)
	}
	if err := applyLiveState(ctx, txQueries, confirmedStates(states)); err != nil {
		writeSessionStateError(w, err, "failed to apply item state")
		return
	}
	reported := make(map[string]struct{}, len(states))
	for _, state := range states {
		vaultState, err := returnedVaultState(ctx, txQueries, state.ItemID)
		if err != nil {
			writeSessionStateError(w, err, "failed to reconcile item")
			return
		}
		if state.Unconfirmed {
			vaultState = "Locked"
		}
		if _, err := txQueries.UpdateCanonicalItemReconciled(ctx, db.UpdateCanonicalItemReconciledParams{
			ID: state.ItemID, VaultState: vaultState,
		}); err != nil {
			writeSessionStateError(w, err, "failed to reconcile item")
			return
		}
		reported[state.ItemID] = struct{}{}
	}
	// Everything else the session holds: the adapter had nothing new to say
	// about these, so their stored state (last heartbeat, or checkout time if
	// none) is already their final state and they just come home as they are.
	// The same CheckedOut compare-and-swap applies, so an id some other path
	// already moved still fails the whole reconcile rather than being freed
	// twice — and that leaves the session Active, where Task 10 can find it.
	for _, itemID := range sessionItemIDs {
		if _, ok := reported[itemID]; ok {
			continue
		}
		vaultState, err := returnedVaultState(ctx, txQueries, itemID)
		if err != nil {
			writeSessionStateError(w, err, "failed to reconcile item")
			return
		}
		if _, err := txQueries.UpdateCanonicalItemReconciled(ctx, db.UpdateCanonicalItemReconciledParams{
			ID: itemID, VaultState: vaultState,
		}); err != nil {
			writeSessionStateError(w, err, "failed to reconcile item")
			return
		}
	}
	if late {
		_, err = txQueries.UpdateCheckoutSessionLateReconciled(ctx, db.UpdateCheckoutSessionLateReconciledParams{
			ID: session.ID, ClaimID: session.ClaimID,
		})
	} else {
		_, err = txQueries.UpdateCheckoutSessionReconciled(ctx, session.ID)
	}
	if err != nil {
		writeSessionStateError(w, err, "failed to close session")
		return
	}
	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to commit reconcile", http.StatusInternalServerError)
		return
	}
	if late {
		log.Printf("session %s: late final report settled %d locked item(s)", session.ID, len(sessionItemIDs))
	}
	w.WriteHeader(http.StatusOK)
}

func (h *SessionsHandler) Active(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	caller := auth.CallerFrom(r, h.Sessions)
	playerID := caller.PlayerID
	gameID := r.URL.Query().Get("gameId")
	if !allowGame(w, caller, gameID) {
		return
	}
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
