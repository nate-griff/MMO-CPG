package api

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/models"
)

// insertStoredDiamondSword seeds a Stored diamond sword at tier 7 (the Task 1
// seed data's diamond_sword base_tier, comfortably under Minecraft's
// max_tier=10 import rule). material='Diamond' matters: the claim-side reverse
// lookup keys on (game, category, subcategory, material), and all six Sword
// mappings share category+subcategory — without the material a session GET
// could not resolve back to minecraft:diamond_sword. A real import always sets
// it (itemsimport.go copies mapping.Material onto the minted row), so leaving
// it NULL here would be seeding state the vault never actually produces.
const insertStoredDiamondSword = `INSERT INTO canonical_items
	(id, owner_id, category, subcategory, tier, material, stats_json, origin_game, origin_item_id, tags_json, vault_state)
	VALUES (?, ?, 'Weapon', 'Sword', 7, 'Diamond', '{}', 'minecraft', 'minecraft:diamond_sword', '[]', 'Stored')`

// insertStoredDiamondSwordWithStats is insertStoredDiamondSword with
// stats_json supplied by the caller, so a heartbeat test can prove durability
// was overwritten rather than merely written into an empty object.
const insertStoredDiamondSwordWithStats = `INSERT INTO canonical_items
	(id, owner_id, category, subcategory, tier, material, stats_json, origin_game, origin_item_id, tags_json, vault_state)
	VALUES (?, ?, 'Weapon', 'Sword', 7, 'Diamond', ?, 'minecraft', 'minecraft:diamond_sword', '[]', 'Stored')`

// insertStoredCoalStack seeds a stackable Material with an explicit quantity —
// the reconcile paths are about quantity, not durability. Material is an
// allowed minecraft import category at tier 7 (Coal's catalog base_tier since
// migration 00006, #117), so it clears Create's eligibility re-check. No
// material column: Coal's catalog row has none either, so this matches what a
// real import mints. The tier must track Coal's catalog base_tier: importing
// coal stacks onto an existing Stored row only when category, subcategory,
// material AND tier all match, so a stale tier here would silently turn the
// stacking tests that use this fixture (e.g. the over-ceiling and overflow
// import tests) into tests that never stack at all.
const insertStoredCoalStack = `INSERT INTO canonical_items
	(id, owner_id, category, subcategory, tier, stats_json, quantity, origin_game, origin_item_id, tags_json, vault_state)
	VALUES (?, ?, 'Material', 'Coal', 7, '{}', ?, 'minecraft', 'minecraft:coal', '[]', 'Stored')`

// createSessionForItems drives the real POST /api/sessions so the
// heartbeat/reconcile tests start from a genuine checkout — items actually
// flipped to CheckedOut and item_ids_json actually written by the vault —
// rather than a hand-built fixture that could disagree with what Create
// produces.
func createSessionForItems(t *testing.T, router http.Handler, cookie *http.Cookie, itemIDs ...string) string {
	t.Helper()
	body, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": itemIDs})
	req := httptest.NewRequest(http.MethodPost, "/api/sessions", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("creating session: expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var created struct {
		ID string `json:"id"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &created); err != nil {
		t.Fatalf("decoding created session %q: %v", rec.Body.String(), err)
	}
	return created.ID
}

func postSessionJSON(t *testing.T, router http.Handler, cookie *http.Cookie, path string, body any) *httptest.ResponseRecorder {
	t.Helper()
	raw, err := json.Marshal(body)
	if err != nil {
		t.Fatalf("marshalling request body: %v", err)
	}
	req := httptest.NewRequest(http.MethodPost, path, bytes.NewReader(raw))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	return rec
}

// getItem re-reads an item straight from the DB, bypassing the API, so state
// assertions can't be fooled by a handler that reports success it didn't write.
func getItem(t *testing.T, queries *db.Queries, itemID string) db.CanonicalItem {
	t.Helper()
	item, err := queries.GetCanonicalItemByID(t.Context(), itemID)
	if err != nil {
		t.Fatalf("GetCanonicalItemByID(%s): %v", itemID, err)
	}
	return item
}

func getCheckoutSession(t *testing.T, queries *db.Queries, sessionID string) db.CheckoutSession {
	t.Helper()
	session, err := queries.GetCheckoutSessionByID(t.Context(), sessionID)
	if err != nil {
		t.Fatalf("GetCheckoutSessionByID(%s): %v", sessionID, err)
	}
	return session
}

func TestEligibilityMarksSeededMinecraftItemEligible(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-1", player.ID); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodPost, "/api/games/minecraft/eligibility", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got []struct {
		ItemID   string `json:"itemId"`
		Eligible bool   `json:"eligible"`
		Reason   string `json:"reason"`
	}
	json.Unmarshal(rec.Body.Bytes(), &got)
	if len(got) != 1 || !got[0].Eligible {
		t.Fatalf("expected 1 eligible item, got %+v", got)
	}
}

// TestEligibilityDeniesCategoryWithNoImportRule pins the spec's explicit
// "ImportRule default clarified: no row means denied" decision at the HTTP
// layer. 'Trinket' has no import_rules row for minecraft, so it must come back
// ineligible rather than falling through to allowed.
func TestEligibilityDeniesCategoryWithNoImportRule(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	const insertTrinket = `INSERT INTO canonical_items
		(id, owner_id, category, subcategory, tier, stats_json, origin_game, origin_item_id, tags_json, vault_state)
		VALUES (?, ?, 'Trinket', 'Amulet', 1, '{}', 'minecraft', 'minecraft:amulet', '[]', 'Stored')`
	if _, err := sqlDB.Exec(insertTrinket, "item-1", player.ID); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodPost, "/api/games/minecraft/eligibility", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got []struct {
		ItemID   string `json:"itemId"`
		Eligible bool   `json:"eligible"`
		Reason   string `json:"reason"`
	}
	json.Unmarshal(rec.Body.Bytes(), &got)
	if len(got) != 1 {
		t.Fatalf("expected 1 result, got %+v", got)
	}
	if got[0].Eligible {
		t.Fatalf("expected item with no matching import rule to be ineligible, got %+v", got[0])
	}
}

// TestEvaluateEligibilityRuleMatrix covers all four branches of the rule
// lookup directly, including the two the seeded Minecraft rules can't reach
// (allowed=0 and over-max-tier).
func TestEvaluateEligibilityRuleMatrix(t *testing.T) {
	rules := []db.ImportRule{
		{GameID: "minecraft", Category: "Weapon", Allowed: 1, MaxTier: sql.NullInt64{Int64: 10, Valid: true}},
		{GameID: "minecraft", Category: "Armor", Allowed: 0, MaxTier: sql.NullInt64{Int64: 10, Valid: true}},
		{GameID: "minecraft", Category: "Tool", Allowed: 1},
	}
	cases := []struct {
		name         string
		item         models.CanonicalItem
		wantEligible bool
		wantReason   string
	}{
		{"allowed under max tier", models.CanonicalItem{ID: "a", OriginGame: "minecraft", Category: "Weapon", Tier: 7}, true, ""},
		{"allowed exactly at max tier", models.CanonicalItem{ID: "b", OriginGame: "minecraft", Category: "Weapon", Tier: 10}, true, ""},
		{"allowed over max tier", models.CanonicalItem{ID: "c", OriginGame: "minecraft", Category: "Weapon", Tier: 11}, false, "tier too high"},
		{"rule present but disallowed", models.CanonicalItem{ID: "d", OriginGame: "minecraft", Category: "Armor", Tier: 1}, false, "category not accepted"},
		{"allowed with no max tier", models.CanonicalItem{ID: "e", OriginGame: "minecraft", Category: "Tool", Tier: 9999}, true, ""},
		{"no rule row at all", models.CanonicalItem{ID: "f", OriginGame: "minecraft", Category: "Trinket", Tier: 1}, false, "category not accepted"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got := evaluateEligibility(tc.item, "minecraft", rules)
			if got.ItemID != tc.item.ID {
				t.Errorf("expected itemId %q, got %q", tc.item.ID, got.ItemID)
			}
			if got.Eligible != tc.wantEligible {
				t.Errorf("expected eligible=%v, got %+v", tc.wantEligible, got)
			}
			if got.Reason != tc.wantReason {
				t.Errorf("expected reason %q, got %q", tc.wantReason, got.Reason)
			}
		})
	}
}

// TestEvaluateEligibilityDeniesWhenRuleSetEmpty covers the
// game-with-no-configured-rules case (an unknown gameId, or one whose seed was
// never applied): denied by default, never a silent allow-all.
func TestEvaluateEligibilityDeniesWhenRuleSetEmpty(t *testing.T) {
	got := evaluateEligibility(models.CanonicalItem{ID: "a", OriginGame: "minecraft", Category: "Weapon", Tier: 1}, "minecraft", nil)
	if got.Eligible {
		t.Fatalf("expected an empty rule set to deny everything, got %+v", got)
	}
}

func TestCreateSessionChecksOutItems(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-1", player.ID); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": []string{"item-1"}})
	req := httptest.NewRequest(http.MethodPost, "/api/sessions", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var created struct {
		ID string `json:"id"`
	}
	json.Unmarshal(rec.Body.Bytes(), &created)

	item, err := queries.GetCanonicalItemByID(t.Context(), "item-1")
	if err != nil {
		t.Fatalf("GetCanonicalItemByID: %v", err)
	}
	if item.VaultState != "CheckedOut" {
		t.Errorf("expected item vault_state=CheckedOut, got %q", item.VaultState)
	}
	if item.CheckedOutToSessionID.String != created.ID {
		t.Errorf("expected checked_out_to_session_id=%q, got %q", created.ID, item.CheckedOutToSessionID.String)
	}
	if item.CheckedOutToGameID.String != "minecraft" {
		t.Errorf("expected checked_out_to_game_id=minecraft, got %q", item.CheckedOutToGameID.String)
	}

	getReq := httptest.NewRequest(http.MethodGet, "/api/sessions/"+created.ID, nil)
	getReq.AddCookie(cookie)
	getRec := httptest.NewRecorder()
	router.ServeHTTP(getRec, getReq)
	if getRec.Code != http.StatusOK {
		t.Fatalf("GET session: expected 200, got %d: %s", getRec.Code, getRec.Body.String())
	}
	var session struct {
		Items []struct {
			NativeItemID string `json:"nativeItemId"`
		} `json:"items"`
	}
	json.Unmarshal(getRec.Body.Bytes(), &session)
	if len(session.Items) != 1 || session.Items[0].NativeItemID != "minecraft:diamond_sword" {
		t.Fatalf("expected 1 item resolved to minecraft:diamond_sword, got %+v", session.Items)
	}

	activeReq := httptest.NewRequest(http.MethodGet, "/api/players/me/sessions/active?gameId=minecraft", nil)
	activeReq.AddCookie(cookie)
	activeRec := httptest.NewRecorder()
	router.ServeHTTP(activeRec, activeReq)
	if activeRec.Code != http.StatusOK {
		t.Fatalf("active session lookup: expected 200, got %d: %s", activeRec.Code, activeRec.Body.String())
	}
}

// insertStoredUnmappedSword is insertStoredDiamondSword's mirror with a
// material ("Unobtainium") that does not appear in any of the seeded Sword
// catalog mappings. Eligibility only checks category and tier (see
// evaluateEligibility), so this item checks out into a session exactly like
// a real one; it is the later reverse lookup on (game, category,
// subcategory, material) in loadSessionItems that has nothing to match,
// simulating an admin having edited game_item_mappings out from under an
// already-checked-out item.
const insertStoredUnmappedSword = `INSERT INTO canonical_items
	(id, owner_id, category, subcategory, tier, material, stats_json, origin_game, origin_item_id, tags_json, vault_state)
	VALUES (?, ?, 'Weapon', 'Sword', 7, 'Unobtainium', '{}', 'minecraft', 'minecraft:unobtainium_sword', '[]', 'Stored')`

// TestGetSessionOmitsUnmappedItemButReturnsTheRest guards loadSessionItems'
// per-item degrade-gracefully behavior: one item with no catalog mapping
// used to fail the whole GET with a 500, making an otherwise-claimable
// session unreachable through the API for every item in it, not just the
// unresolvable one.
func TestGetSessionOmitsUnmappedItemButReturnsTheRest(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-mapped", player.ID); err != nil {
		t.Fatalf("seeding mapped item: %v", err)
	}
	if _, err := sqlDB.Exec(insertStoredUnmappedSword, "item-unmapped", player.ID); err != nil {
		t.Fatalf("seeding unmapped item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	sessionID := createSessionForItems(t, router, cookie, "item-mapped", "item-unmapped")

	getReq := httptest.NewRequest(http.MethodGet, "/api/sessions/"+sessionID, nil)
	getReq.AddCookie(cookie)
	getRec := httptest.NewRecorder()
	router.ServeHTTP(getRec, getReq)
	if getRec.Code != http.StatusOK {
		t.Fatalf("expected 200 despite one unmapped item, got %d: %s", getRec.Code, getRec.Body.String())
	}

	var session struct {
		Items []struct {
			NativeItemID string `json:"nativeItemId"`
		} `json:"items"`
	}
	if err := json.Unmarshal(getRec.Body.Bytes(), &session); err != nil {
		t.Fatalf("decoding session %q: %v", getRec.Body.String(), err)
	}
	if len(session.Items) != 1 || session.Items[0].NativeItemID != "minecraft:diamond_sword" {
		t.Fatalf("expected exactly the mapped item, got %+v", session.Items)
	}
}

// A finished session stays readable after the player sells what came home from
// it, which deletes the item's row.
func TestGetFinishedSessionOmitsAnItemSoldSince(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateWallet(t.Context(), player.ID)
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-sold", player.ID, 10); err != nil {
		t.Fatalf("seeding coal: %v", err)
	}
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-kept", player.ID); err != nil {
		t.Fatalf("seeding sword: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	sessionID := createSessionForItems(t, router, cookie, "item-sold", "item-kept")
	if rec := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/reconcile", map[string]any{}); rec.Code != http.StatusOK {
		t.Fatalf("reconcile: expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	if rec := postSell(t, router, cookie, "Coal", 10); rec.Code != http.StatusOK {
		t.Fatalf("sell: expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	rec := getPath(router, cookie, "/api/sessions/"+sessionID)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got struct {
		Status string `json:"status"`
		Items  []struct {
			NativeItemID string `json:"nativeItemId"`
		} `json:"items"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("decoding session %q: %v", rec.Body.String(), err)
	}
	if got.Status != "Reconciled" || len(got.Items) != 1 || got.Items[0].NativeItemID != "minecraft:diamond_sword" {
		t.Errorf("expected a Reconciled session with only the sword, got %+v", got)
	}
}

// TestCreateSessionRejectsItemsNotOwnedByCaller is the core anti-dupe guard:
// itemIds arrive from the client, so ownership is re-checked server-side and a
// foreign item must neither be checked out nor leak into a session.
func TestCreateSessionRejectsItemsNotOwnedByCaller(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	victim, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-2", DiscordID: "d-2", Username: "victim"})
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-1", player.ID); err != nil {
		t.Fatalf("seeding own item: %v", err)
	}
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-2", victim.ID); err != nil {
		t.Fatalf("seeding victim item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": []string{"item-1", "item-2"}})
	req := httptest.NewRequest(http.MethodPost, "/api/sessions", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for an item owned by another player, got %d: %s", rec.Code, rec.Body.String())
	}

	// The whole checkout must roll back — the caller's own item stays Stored.
	for _, id := range []string{"item-1", "item-2"} {
		item, err := queries.GetCanonicalItemByID(t.Context(), id)
		if err != nil {
			t.Fatalf("GetCanonicalItemByID(%s): %v", id, err)
		}
		if item.VaultState != "Stored" {
			t.Errorf("expected %s to stay Stored after a rejected checkout, got %q", id, item.VaultState)
		}
	}
}

// TestCreateSessionRejectsAlreadyCheckedOutItem stops the same vault item from
// being issued into a second session while it is still live in a game.
func TestCreateSessionRejectsAlreadyCheckedOutItem(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-1", player.ID); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	if _, err := sqlDB.Exec(`UPDATE canonical_items SET vault_state = 'CheckedOut' WHERE id = 'item-1'`); err != nil {
		t.Fatalf("marking item CheckedOut: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": []string{"item-1"}})
	req := httptest.NewRequest(http.MethodPost, "/api/sessions", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for an already-CheckedOut item, got %d: %s", rec.Code, rec.Body.String())
	}
}

// TestCreateSessionRejectsDuplicateItemIDs closes the other half of the dupe
// hole: one vault item listed twice would otherwise be spawned twice by the
// adapter reading item_ids_json.
func TestCreateSessionRejectsDuplicateItemIDs(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-1", player.ID); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": []string{"item-1", "item-1"}})
	req := httptest.NewRequest(http.MethodPost, "/api/sessions", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for duplicate item ids, got %d: %s", rec.Code, rec.Body.String())
	}
	item, err := queries.GetCanonicalItemByID(t.Context(), "item-1")
	if err != nil {
		t.Fatalf("GetCanonicalItemByID: %v", err)
	}
	if item.VaultState != "Stored" {
		t.Errorf("expected item to stay Stored after a rejected checkout, got %q", item.VaultState)
	}
}

// TestCreateSessionRejectsIneligibleItem pins the write-path half of the
// spec's "no import_rules row means denied" decision: /eligibility is only
// advisory, so Create must independently re-run evaluateEligibility inside
// its transaction rather than trusting whatever the client already saw. This
// guards against that re-check being silently deleted from Create — every
// other TestCreateSession* case here uses items that pass eligibility, so
// none of them would fail if the eligibility branch vanished.
func TestCreateSessionRejectsIneligibleItem(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	const insertTrinket = `INSERT INTO canonical_items
		(id, owner_id, category, subcategory, tier, stats_json, origin_game, origin_item_id, tags_json, vault_state)
		VALUES (?, ?, 'Trinket', 'Amulet', 1, '{}', 'minecraft', 'minecraft:amulet', '[]', 'Stored')`
	if _, err := sqlDB.Exec(insertTrinket, "item-1", player.ID); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": []string{"item-1"}})
	req := httptest.NewRequest(http.MethodPost, "/api/sessions", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for an item with no matching import rule, got %d: %s", rec.Code, rec.Body.String())
	}

	item, err := queries.GetCanonicalItemByID(t.Context(), "item-1")
	if err != nil {
		t.Fatalf("GetCanonicalItemByID: %v", err)
	}
	if item.VaultState != "Stored" {
		t.Errorf("expected item to stay Stored after a rejected checkout, got %q", item.VaultState)
	}
}

// TestGetSessionRejectsAnotherPlayersSession — sessions carry no per-session
// token (see the spec's deviation note), so the owner check on every session
// route is the only thing standing between a guessed id and someone else's
// items.
func TestGetSessionRejectsAnotherPlayersSession(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	owner, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "owner"})
	intruder, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-2", DiscordID: "d-2", Username: "intruder"})
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-1", owner.ID); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	ownerCookie := seedSession(t, sessions, owner.ID)

	body, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": []string{"item-1"}})
	req := httptest.NewRequest(http.MethodPost, "/api/sessions", bytes.NewReader(body))
	req.AddCookie(ownerCookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("creating session: expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var created struct {
		ID string `json:"id"`
	}
	json.Unmarshal(rec.Body.Bytes(), &created)

	intruderCookie := seedSession(t, sessions, intruder.ID)
	getReq := httptest.NewRequest(http.MethodGet, "/api/sessions/"+created.ID, nil)
	getReq.AddCookie(intruderCookie)
	getRec := httptest.NewRecorder()
	router.ServeHTTP(getRec, getReq)
	if getRec.Code != http.StatusForbidden {
		t.Fatalf("expected 403 reading another player's session, got %d: %s", getRec.Code, getRec.Body.String())
	}
}

// TestGetSessionReturns404ForMissingSession is the regression half of the
// item 5 error-code fidelity fix: a genuinely missing session id (the
// sql.ErrNoRows case) must still come back 404, not be accidentally flipped
// to 500 by the new "distinguish sql.ErrNoRows from other errors" branch.
func TestGetSessionReturns404ForMissingSession(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodGet, "/api/sessions/does-not-exist", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusNotFound {
		t.Fatalf("expected 404 for a genuinely missing session, got %d: %s", rec.Code, rec.Body.String())
	}
}

// TestGetSessionReturns500ForGenuineDriverFailure is the new half of the item
// 5 fix: before, Get folded *any* error out of GetCheckoutSessionByID
// (including a real driver/DB failure) into a flat 404. Dropping the table
// GetCheckoutSessionByID reads out from under a session id that does exist
// simulates exactly that kind of genuine failure -- distinct from
// sql.ErrNoRows -- so it must now surface as 500, not 404.
func TestGetSessionReturns500ForGenuineDriverFailure(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-1", player.ID); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	sessionID := createSessionForItems(t, router, cookie, "item-1")

	if _, err := sqlDB.Exec(`DROP TABLE checkout_sessions`); err != nil {
		t.Fatalf("dropping checkout_sessions to simulate a driver failure: %v", err)
	}

	req := httptest.NewRequest(http.MethodGet, "/api/sessions/"+sessionID, nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500 for a genuine driver failure reading the session, got %d: %s", rec.Code, rec.Body.String())
	}
}

func TestHeartbeatUpdatesItemDurabilityAndSessionTimestamp(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredDiamondSwordWithStats, "item-1", player.ID, `{"durability":1}`); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	sessionID := createSessionForItems(t, router, cookie, "item-1")

	rec := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/heartbeat", map[string]any{
		"items": []map[string]any{{"itemId": "item-1", "durability": 0.5, "quantity": 1}},
	})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	item := getItem(t, queries, "item-1")
	if item.StatsJson != `{"durability":0.5}` {
		t.Errorf("expected updated durability in stats_json, got %q", item.StatsJson)
	}
	if item.VaultState != "CheckedOut" {
		t.Errorf("expected item to remain CheckedOut after heartbeat, got %q", item.VaultState)
	}
	// last_heartbeat_at is the whole point of the second write: Task 10's
	// abandon sweep decides a session crashed from this column, so a heartbeat
	// that updated items but not the timestamp would hide a dead session.
	session := getCheckoutSession(t, queries, sessionID)
	if !session.LastHeartbeatAt.Valid {
		t.Errorf("expected last_heartbeat_at to be set after a heartbeat, got NULL")
	}
	if session.Status != "Active" {
		t.Errorf("expected session to stay Active after a heartbeat, got %q", session.Status)
	}
}

// TestHeartbeatAppliesPartialItemReport pins that reporting a subset is legal:
// the adapter only needs to send items whose state actually changed, so a body
// naming one of a session's two items must update exactly that one instead of
// being rejected (or silently zeroing the item it didn't mention).
func TestHeartbeatAppliesPartialItemReport(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredDiamondSwordWithStats, "item-1", player.ID, `{"durability":1}`); err != nil {
		t.Fatalf("seeding item 1: %v", err)
	}
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-2", player.ID, 10); err != nil {
		t.Fatalf("seeding item 2: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	sessionID := createSessionForItems(t, router, cookie, "item-1", "item-2")

	rec := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/heartbeat", map[string]any{
		"items": []map[string]any{{"itemId": "item-1", "durability": 0.25}},
	})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 for a partial item report, got %d: %s", rec.Code, rec.Body.String())
	}

	reported := getItem(t, queries, "item-1")
	if reported.StatsJson != `{"durability":0.25}` {
		t.Errorf("expected the reported item's durability to be applied, got %q", reported.StatsJson)
	}
	unreported := getItem(t, queries, "item-2")
	if unreported.StatsJson != `{}` || unreported.Quantity != 10 {
		t.Errorf("expected the unreported item to be untouched, got stats=%q qty=%d", unreported.StatsJson, unreported.Quantity)
	}
	if unreported.VaultState != "CheckedOut" {
		t.Errorf("expected the unreported item to stay CheckedOut, got %q", unreported.VaultState)
	}
}

// TestHeartbeatClampsOutOfRangeDurability is item 1's durability guard: a
// fraction outside [0,1] is meaningless and flows straight to the mod's
// claim path as DurabilityFraction, so applyLiveState must clamp it into
// range rather than reject the whole heartbeat (a buggy or malicious mod
// reporting durability -5.0 must not fail the request, and must not be
// written verbatim either).
func TestHeartbeatClampsOutOfRangeDurability(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredDiamondSwordWithStats, "item-1", player.ID, `{"durability":1}`); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	// No recorded durability, so nothing but the clamp limits what is stored.
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-2", player.ID); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	sessionID := createSessionForItems(t, router, cookie, "item-1", "item-2")

	belowRange := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/heartbeat", map[string]any{
		"items": []map[string]any{{"itemId": "item-1", "durability": -5.0}},
	})
	if belowRange.Code != http.StatusOK {
		t.Fatalf("expected 200 (clamped, not rejected) for durability -5.0, got %d: %s", belowRange.Code, belowRange.Body.String())
	}
	clampedLow := getItem(t, queries, "item-1")
	if clampedLow.StatsJson != `{"durability":0}` {
		t.Errorf("expected durability clamped to 0, got %q", clampedLow.StatsJson)
	}

	aboveRange := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/heartbeat", map[string]any{
		"items": []map[string]any{{"itemId": "item-2", "durability": 5.0}},
	})
	if aboveRange.Code != http.StatusOK {
		t.Fatalf("expected 200 (clamped, not rejected) for durability 5.0, got %d: %s", aboveRange.Code, aboveRange.Body.String())
	}
	clampedHigh := getItem(t, queries, "item-2")
	if clampedHigh.StatsJson != `{"durability":1}` {
		t.Errorf("expected durability clamped to 1, got %q", clampedHigh.StatsJson)
	}
}

// TestHeartbeatClampsQuantityToCurrentRowValue is item 1's quantity guard: a
// heartbeat/reconcile reports how much of an item survived gameplay, so it
// can only decrease or stay the same relative to the row's current
// quantity, never exceed it. A buggy or malicious mod reporting
// quantity=999999999 must be clamped down to the row's current quantity
// (10), not accepted as-is.
func TestHeartbeatClampsQuantityToCurrentRowValue(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 10); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	sessionID := createSessionForItems(t, router, cookie, "item-1")

	rec := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/heartbeat", map[string]any{
		"items": []map[string]any{{"itemId": "item-1", "quantity": 999999999}},
	})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 (clamped, not rejected) for an over-quantity report, got %d: %s", rec.Code, rec.Body.String())
	}
	item := getItem(t, queries, "item-1")
	if item.Quantity != 10 {
		t.Errorf("expected quantity clamped to the row's current value 10, got %d", item.Quantity)
	}
}

// TestHeartbeatClampsNegativeQuantityToZero covers the other end of the same
// guard: a negative reported quantity is just as meaningless as one above the
// current row value, and must clamp to 0 rather than being written verbatim
// or rejecting the request.
func TestHeartbeatClampsNegativeQuantityToZero(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 10); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	sessionID := createSessionForItems(t, router, cookie, "item-1")

	rec := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/heartbeat", map[string]any{
		"items": []map[string]any{{"itemId": "item-1", "quantity": -5}},
	})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 (clamped, not rejected) for a negative quantity report, got %d: %s", rec.Code, rec.Body.String())
	}
	item := getItem(t, queries, "item-1")
	if item.Quantity != 0 {
		t.Errorf("expected quantity clamped to 0, got %d", item.Quantity)
	}
}

// TestHeartbeatRejectsAnotherPlayersCheckedOutItem is the authorization guard
// on the request body. Owning an Active session says nothing about *which*
// item rows the caller may write through it: the itemIds are client-supplied,
// so each is checked against the session's own item_ids_json.
//
// The victim's item is deliberately CheckedOut in the victim's own live
// session, not merely Stored. That's what makes this test prove the membership
// check rather than the CheckedOut compare-and-swap in the SQL: the CAS
// happily passes on a genuinely checked-out row, so without the membership
// check the attacker's heartbeat really would overwrite another player's live
// item state. The valid id is listed first on purpose — the rejection must
// happen before the update loop runs, so neither item moves.
func TestHeartbeatRejectsAnotherPlayersCheckedOutItem(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	victim, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-2", DiscordID: "d-2", Username: "victim"})
	if _, err := sqlDB.Exec(insertStoredDiamondSwordWithStats, "item-1", player.ID, `{"durability":1}`); err != nil {
		t.Fatalf("seeding own item: %v", err)
	}
	if _, err := sqlDB.Exec(insertStoredDiamondSwordWithStats, "item-2", victim.ID, `{"durability":1}`); err != nil {
		t.Fatalf("seeding victim item: %v", err)
	}
	victimCookie := seedSession(t, sessions, victim.ID)
	createSessionForItems(t, router, victimCookie, "item-2")

	cookie := seedSession(t, sessions, player.ID)
	sessionID := createSessionForItems(t, router, cookie, "item-1")

	rec := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/heartbeat", map[string]any{
		"items": []map[string]any{
			{"itemId": "item-1", "durability": 0.5},
			{"itemId": "item-2", "durability": 0.01, "quantity": 99},
		},
	})
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for an item id outside the session, got %d: %s", rec.Code, rec.Body.String())
	}
	if !strings.Contains(rec.Body.String(), "not part of this session") {
		t.Errorf("expected the session-membership rejection, got %q", rec.Body.String())
	}

	foreign := getItem(t, queries, "item-2")
	if foreign.StatsJson != `{"durability":1}` || foreign.Quantity != 1 {
		t.Errorf("expected another player's item to be untouched, got stats=%q qty=%d", foreign.StatsJson, foreign.Quantity)
	}
	if foreign.VaultState != "CheckedOut" || foreign.OwnerID != victim.ID {
		t.Errorf("expected another player's item to stay CheckedOut and owned, got state=%q owner=%q", foreign.VaultState, foreign.OwnerID)
	}
	// All-or-nothing: the caller's own item must not have been written either.
	own := getItem(t, queries, "item-1")
	if own.StatsJson != `{"durability":1}` {
		t.Errorf("expected a rejected heartbeat to write nothing at all, got stats=%q for the valid item", own.StatsJson)
	}
	session := getCheckoutSession(t, queries, sessionID)
	if session.LastHeartbeatAt.Valid {
		t.Errorf("expected a rejected heartbeat to leave last_heartbeat_at NULL")
	}
}

// TestHeartbeatRollsBackWhenAnItemIsNoLongerCheckedOut proves Heartbeat's two
// writes — the item rows and checkout_sessions.last_heartbeat_at — are one
// transaction. item-2 is forced back to Stored behind the handler's back, so
// its compare-and-swap misses after item-1 has already been written. Both must
// roll back: Task 10's abandon sweep reads last_heartbeat_at to decide a
// session died, so a half-applied heartbeat is exactly the state that would
// make a live session look abandoned or a dead one look healthy.
func TestHeartbeatRollsBackWhenAnItemIsNoLongerCheckedOut(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredDiamondSwordWithStats, "item-1", player.ID, `{"durability":1}`); err != nil {
		t.Fatalf("seeding item 1: %v", err)
	}
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-2", player.ID, 20); err != nil {
		t.Fatalf("seeding item 2: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	sessionID := createSessionForItems(t, router, cookie, "item-1", "item-2")
	if _, err := sqlDB.Exec(`UPDATE canonical_items SET vault_state = 'Stored' WHERE id = 'item-2'`); err != nil {
		t.Fatalf("forcing item 2 out of CheckedOut: %v", err)
	}

	rec := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/heartbeat", map[string]any{
		"items": []map[string]any{
			{"itemId": "item-1", "durability": 0.5},
			{"itemId": "item-2", "quantity": 5},
		},
	})
	if rec.Code != http.StatusConflict {
		t.Fatalf("expected 409 when an item is no longer checked out, got %d: %s", rec.Code, rec.Body.String())
	}

	rolledBack := getItem(t, queries, "item-1")
	if rolledBack.StatsJson != `{"durability":1}` {
		t.Errorf("expected item-1's live-state write to roll back, got stats=%q", rolledBack.StatsJson)
	}
	session := getCheckoutSession(t, queries, sessionID)
	if session.LastHeartbeatAt.Valid {
		t.Errorf("expected last_heartbeat_at to stay NULL when the heartbeat failed")
	}
}

// TestHeartbeatRejectsAnotherPlayersSession covers the other half of the
// guard: sessions carry no per-session token, so the player_id check on the
// session row is all that stops a guessed session id from being driven by
// someone else.
func TestHeartbeatRejectsAnotherPlayersSession(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	owner, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "owner"})
	intruder, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-2", DiscordID: "d-2", Username: "intruder"})
	if _, err := sqlDB.Exec(insertStoredDiamondSwordWithStats, "item-1", owner.ID, `{"durability":1}`); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	ownerCookie := seedSession(t, sessions, owner.ID)
	sessionID := createSessionForItems(t, router, ownerCookie, "item-1")

	intruderCookie := seedSession(t, sessions, intruder.ID)
	rec := postSessionJSON(t, router, intruderCookie, "/api/sessions/"+sessionID+"/heartbeat", map[string]any{
		"items": []map[string]any{{"itemId": "item-1", "durability": 0.01}},
	})
	if rec.Code != http.StatusNotFound {
		t.Fatalf("expected 404 driving another player's session, got %d: %s", rec.Code, rec.Body.String())
	}
	item := getItem(t, queries, "item-1")
	if item.StatsJson != `{"durability":1}` {
		t.Errorf("expected the owner's item to be untouched, got %q", item.StatsJson)
	}
}

// TestReconcileRejectsAnotherPlayersSession mirrors
// TestHeartbeatRejectsAnotherPlayersSession above. Should-fix #4 moved
// Reconcile off requireOwnedActiveSession (so it could add the
// Reconciled/Abandoned status split that helper's plain Active-or-not check
// can't express), so this exercises the rewritten ownership check directly
// rather than relying on Heartbeat's coverage of a once-shared code path to
// stand in for it.
func TestReconcileRejectsAnotherPlayersSession(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	owner, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "owner"})
	intruder, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-2", DiscordID: "d-2", Username: "intruder"})
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", owner.ID, 10); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	ownerCookie := seedSession(t, sessions, owner.ID)
	sessionID := createSessionForItems(t, router, ownerCookie, "item-1")

	intruderCookie := seedSession(t, sessions, intruder.ID)
	rec := postSessionJSON(t, router, intruderCookie, "/api/sessions/"+sessionID+"/reconcile", map[string]any{
		"items": []map[string]any{{"itemId": "item-1", "quantity": 0}},
	})
	if rec.Code != http.StatusNotFound {
		t.Fatalf("expected 404 reconciling another player's session, got %d: %s", rec.Code, rec.Body.String())
	}
	item := getItem(t, queries, "item-1")
	if item.VaultState != "CheckedOut" || item.Quantity != 10 {
		t.Errorf("expected the owner's item to be untouched, got state=%q qty=%d", item.VaultState, item.Quantity)
	}
	session := getCheckoutSession(t, queries, sessionID)
	if session.Status != "Active" {
		t.Errorf("expected the owner's session to remain Active, got %q", session.Status)
	}
}

// TestHeartbeatReturns500ForGenuineDriverFailureOnSessionLookup is item 5's
// fix applied to requireOwnedActiveSession, mirroring
// TestGetSessionReturns500ForGenuineDriverFailure: before the fix, its caller
// folded *any* error out of requireOwnedActiveSession -- including a real
// driver/DB failure on its own GetCheckoutSessionByID call -- into a flat
// 404. Dropping the table out from under an otherwise-valid, Active session
// simulates that genuine failure, so it must now surface as 500.
// TestReconcileReturns500ForGenuineDriverFailureOnSessionLookup below pins
// the identical contract for Reconcile's own, separate session resolution.
func TestHeartbeatReturns500ForGenuineDriverFailureOnSessionLookup(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredDiamondSwordWithStats, "item-1", player.ID, `{"durability":1}`); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	sessionID := createSessionForItems(t, router, cookie, "item-1")

	if _, err := sqlDB.Exec(`DROP TABLE checkout_sessions`); err != nil {
		t.Fatalf("dropping checkout_sessions to simulate a driver failure: %v", err)
	}

	rec := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/heartbeat", map[string]any{
		"items": []map[string]any{{"itemId": "item-1", "durability": 0.5}},
	})
	if rec.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500 for a genuine driver failure resolving the session, got %d: %s", rec.Code, rec.Body.String())
	}
}

// TestReconcileReturns500ForGenuineDriverFailureOnSessionLookup is
// TestHeartbeatReturns500ForGenuineDriverFailureOnSessionLookup's counterpart
// for Reconcile's own GetCheckoutSessionByID call (Should-fix #4 moved this
// off the shared requireOwnedActiveSession helper): a genuine driver failure
// must still surface as 500, not get folded into the new 404/409/200 status
// mapping.
func TestReconcileReturns500ForGenuineDriverFailureOnSessionLookup(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 10); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	sessionID := createSessionForItems(t, router, cookie, "item-1")

	if _, err := sqlDB.Exec(`DROP TABLE checkout_sessions`); err != nil {
		t.Fatalf("dropping checkout_sessions to simulate a driver failure: %v", err)
	}

	rec := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/reconcile", map[string]any{
		"items": []map[string]any{{"itemId": "item-1", "quantity": 0}},
	})
	if rec.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500 for a genuine driver failure resolving the session, got %d: %s", rec.Code, rec.Body.String())
	}
}

func TestReconcileReturnsItemsToStored(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 10); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	sessionID := createSessionForItems(t, router, cookie, "item-1")

	rec := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/reconcile", map[string]any{
		"items": []map[string]any{{"itemId": "item-1", "quantity": 6}},
	})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	item := getItem(t, queries, "item-1")
	if item.VaultState != "Stored" || item.Quantity != 6 {
		t.Errorf("expected Stored qty=6, got state=%q qty=%d", item.VaultState, item.Quantity)
	}
	// The checked-out pointers must be cleared too, or the item stays
	// attributed to a session that no longer exists.
	if item.CheckedOutToGameID.Valid || item.CheckedOutToSessionID.Valid {
		t.Errorf("expected checked-out pointers cleared, got game=%v session=%v", item.CheckedOutToGameID, item.CheckedOutToSessionID)
	}

	session := getCheckoutSession(t, queries, sessionID)
	if session.Status != "Reconciled" {
		t.Errorf("expected session status Reconciled, got %q", session.Status)
	}
	if !session.EndedAt.Valid {
		t.Errorf("expected ended_at to be set on a reconciled session")
	}

	// Reconcile must not be re-*applied*: the session is no longer Active, so
	// a second call can't re-run the item flips. But per Should-fix #4, a
	// replay of an already-Reconciled session must look like the success it
	// actually is (200), not an error -- a client whose earlier response was
	// lost (e.g. to the write-timeout race Reconcile's own doc comment
	// describes) must be able to retry forever and eventually see success,
	// not a permanent-looking 404 for a reconcile that already worked.
	replay := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/reconcile", map[string]any{
		"items": []map[string]any{{"itemId": "item-1", "quantity": 99}},
	})
	if replay.Code != http.StatusOK {
		t.Fatalf("expected 200 (idempotent replay) reconciling an already-reconciled session, got %d: %s", replay.Code, replay.Body.String())
	}
	if again := getItem(t, queries, "item-1"); again.Quantity != 6 {
		t.Errorf("expected a replayed reconcile to change nothing, got qty=%d", again.Quantity)
	}
}

// TestReconcileOnAbandonedSessionReturns409 is Should-fix #4's other terminal
// case: a session Task 10's sweep already flipped to Abandoned (and already
// returned its items to the vault) is not coming back, unlike a Reconciled
// session's idempotent-success case above. The caller needs a distinct,
// unambiguous signal that retrying is pointless -- a 409, not a 404
// indistinguishable from "this session id never existed", and not the 200
// idempotent-success response an already-Reconciled session gets.
func TestReconcileOnAbandonedSessionReturns409(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 10); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	sessionID := createSessionForItems(t, router, cookie, "item-1")

	// Mirrors TestCreateSessionAllowedAfterPriorSessionAbandoned's fixture:
	// simulate the abandon sweep directly rather than waiting out real
	// heartbeat timeouts.
	if _, err := sqlDB.Exec(`UPDATE checkout_sessions SET status = 'Abandoned' WHERE id = ?`, sessionID); err != nil {
		t.Fatalf("marking session Abandoned: %v", err)
	}

	rec := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/reconcile", map[string]any{
		"items": []map[string]any{{"itemId": "item-1", "quantity": 99}},
	})
	if rec.Code != http.StatusConflict {
		t.Fatalf("expected 409 reconciling an Abandoned session, got %d: %s", rec.Code, rec.Body.String())
	}
	var body map[string]string
	if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil {
		t.Fatalf("decoding response body %q: %v", rec.Body.String(), err)
	}
	if body["error"] == "" {
		t.Errorf("expected a distinct, non-empty error body for the Abandoned case, got %q", rec.Body.String())
	}
	if item := getItem(t, queries, "item-1"); item.Quantity != 10 {
		t.Errorf("expected an Abandoned-session reconcile attempt to change nothing, got qty=%d", item.Quantity)
	}
}

// TestReconcileOnMissingSessionReturns404 pins the third leg of Should-fix
// #4's mapping: a session id that never existed at all must still 404, the
// same as before this fix -- only the Reconciled/Abandoned terminal states
// changed.
func TestReconcileOnMissingSessionReturns404(t *testing.T) {
	router, sessions, _, _ := newTestRouter(t)
	cookie := seedSession(t, sessions, "player-1")

	rec := postSessionJSON(t, router, cookie, "/api/sessions/no-such-session/reconcile", map[string]any{
		"items": []map[string]any{},
	})
	if rec.Code != http.StatusNotFound {
		t.Fatalf("expected 404 reconciling a nonexistent session, got %d: %s", rec.Code, rec.Body.String())
	}
}

func TestReconcileMarksZeroQuantityConsumed(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 1); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	sessionID := createSessionForItems(t, router, cookie, "item-1")

	rec := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/reconcile", map[string]any{
		"items": []map[string]any{{"itemId": "item-1", "quantity": 0}},
	})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	item := getItem(t, queries, "item-1")
	if item.VaultState != "Consumed" {
		t.Errorf("expected Consumed for quantity 0, got %q", item.VaultState)
	}
}

// TestReconcileClosesOutUnreportedSessionItems covers the coverage half of the
// membership rule: the adapter only reports items whose state changed, so a
// reconcile body is legitimately a subset of the session. Finalising only that
// subset while flipping the session to Reconciled would strand the rest at
// CheckedOut forever — Task 10's abandon sweep only scans Active sessions, and
// Phase 1 ships no admin unlock path, so the player would simply lose them.
// Every session item must come home, reported or not.
func TestReconcileClosesOutUnreportedSessionItems(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 10); err != nil {
		t.Fatalf("seeding reported item: %v", err)
	}
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-2", player.ID, 20); err != nil {
		t.Fatalf("seeding unreported item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	sessionID := createSessionForItems(t, router, cookie, "item-1", "item-2")

	// Only item-1 is named; item-2 is left out exactly as a real adapter would
	// leave out an item nothing happened to.
	rec := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/reconcile", map[string]any{
		"items": []map[string]any{{"itemId": "item-1", "quantity": 6}},
	})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	reportedItem := getItem(t, queries, "item-1")
	if reportedItem.VaultState != "Stored" || reportedItem.Quantity != 6 {
		t.Errorf("expected the reported item Stored qty=6, got state=%q qty=%d", reportedItem.VaultState, reportedItem.Quantity)
	}

	// The unreported item comes back Stored with the quantity already on the
	// row — never Consumed, since the mod never said it was used up.
	unreported := getItem(t, queries, "item-2")
	if unreported.VaultState != "Stored" {
		t.Errorf("expected the unreported session item to come home Stored, got %q", unreported.VaultState)
	}
	if unreported.Quantity != 20 {
		t.Errorf("expected the unreported item to keep its last-known quantity 20, got %d", unreported.Quantity)
	}
	if unreported.CheckedOutToGameID.Valid || unreported.CheckedOutToSessionID.Valid {
		t.Errorf("expected the unreported item's checked-out pointers cleared, got game=%v session=%v",
			unreported.CheckedOutToGameID, unreported.CheckedOutToSessionID)
	}

	session := getCheckoutSession(t, queries, sessionID)
	if session.Status != "Reconciled" {
		t.Errorf("expected session status Reconciled, got %q", session.Status)
	}
}

// TestReconcileRejectsItemFromAnotherSession is the sharper half of the
// membership guard: item-2 is the caller's own item, checked out in the
// caller's own second session. So neither an ownership check nor the
// CheckedOut compare-and-swap would stop it — only membership in *this*
// session's item_ids_json does. Left unguarded, reconciling session A while
// naming session B's item would flip an item that is still live in-game to
// Consumed, destroying it while a copy is still spawned.
func TestReconcileRejectsItemFromAnotherSession(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 10); err != nil {
		t.Fatalf("seeding session A item: %v", err)
	}
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-2", player.ID, 64); err != nil {
		t.Fatalf("seeding session B item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	sessionA := createSessionForItems(t, router, cookie, "item-1")
	// Session B is seeded directly via SQL, under a different game_id, rather
	// than through POST /api/sessions: issue #63 closed off ever having two
	// Active sessions for the same (player, game) — both at the handler
	// level (409) and now, via migration 00004, at the schema level too (a
	// partial unique index), so a second same-game Active session can no
	// longer exist even via a raw insert. This test's actual target is
	// Reconcile's cross-session item-membership check, which is independent
	// of which game a session belongs to, so a distinct game_id keeps the
	// fixture legal while still proving item-2 (owned by a different, still
	// Active session) can't be reconciled through session A. Mirrors the
	// reconcile package's own seedStaleSession fixture pattern for the same
	// reason — going around the handler for a state it no longer allows.
	if _, err := sqlDB.Exec(
		`INSERT INTO checkout_sessions (id, player_id, game_id, item_ids_json, status) VALUES (?, ?, 'other-game', '["item-2"]', 'Active')`,
		"session-b", player.ID,
	); err != nil {
		t.Fatalf("seeding session B: %v", err)
	}
	if _, err := sqlDB.Exec(
		`UPDATE canonical_items SET vault_state = 'CheckedOut', checked_out_to_game_id = 'other-game', checked_out_to_session_id = 'session-b' WHERE id = 'item-2'`,
	); err != nil {
		t.Fatalf("checking out session B item: %v", err)
	}

	rec := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionA+"/reconcile", map[string]any{
		"items": []map[string]any{
			{"itemId": "item-1", "quantity": 6},
			{"itemId": "item-2", "quantity": 0},
		},
	})
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for an item id outside the session, got %d: %s", rec.Code, rec.Body.String())
	}
	if !strings.Contains(rec.Body.String(), "not part of this session") {
		t.Errorf("expected the session-membership rejection, got %q", rec.Body.String())
	}

	outside := getItem(t, queries, "item-2")
	if outside.VaultState != "CheckedOut" || outside.Quantity != 64 {
		t.Errorf("expected the other session's item untouched, got state=%q qty=%d", outside.VaultState, outside.Quantity)
	}
	// All-or-nothing again: this session's own item must still be live in the
	// game, and the session still open.
	inSession := getItem(t, queries, "item-1")
	if inSession.VaultState != "CheckedOut" || inSession.Quantity != 10 {
		t.Errorf("expected a rejected reconcile to write nothing, got state=%q qty=%d", inSession.VaultState, inSession.Quantity)
	}
	session := getCheckoutSession(t, queries, sessionA)
	if session.Status != "Active" || session.EndedAt.Valid {
		t.Errorf("expected a rejected reconcile to leave the session Active, got status=%q endedAt=%v", session.Status, session.EndedAt)
	}
}

// TestReconcileRollsBackWhenAnItemIsNoLongerCheckedOut proves the handler's
// writes are one transaction rather than a sequence of independent updates.
// item-2 is forced back to Stored behind the handler's back (what a concurrent
// abandon sweep or a second reconcile would do), so its compare-and-swap
// misses partway through a two-item reconcile. Everything already written for
// item-1 must roll back with it: a reconcile that freed half a session's items
// and left the session Active would put those items simultaneously spendable
// in the vault and live in the game.
func TestReconcileRollsBackWhenAnItemIsNoLongerCheckedOut(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 10); err != nil {
		t.Fatalf("seeding item 1: %v", err)
	}
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-2", player.ID, 20); err != nil {
		t.Fatalf("seeding item 2: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	sessionID := createSessionForItems(t, router, cookie, "item-1", "item-2")
	if _, err := sqlDB.Exec(`UPDATE canonical_items SET vault_state = 'Stored' WHERE id = 'item-2'`); err != nil {
		t.Fatalf("forcing item 2 out of CheckedOut: %v", err)
	}

	rec := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/reconcile", map[string]any{
		"items": []map[string]any{
			{"itemId": "item-1", "quantity": 5},
			{"itemId": "item-2", "quantity": 5},
		},
	})
	if rec.Code != http.StatusConflict {
		t.Fatalf("expected 409 when an item is no longer checked out, got %d: %s", rec.Code, rec.Body.String())
	}

	rolledBack := getItem(t, queries, "item-1")
	if rolledBack.VaultState != "CheckedOut" || rolledBack.Quantity != 10 {
		t.Errorf("expected item-1's writes to roll back, got state=%q qty=%d", rolledBack.VaultState, rolledBack.Quantity)
	}
	session := getCheckoutSession(t, queries, sessionID)
	if session.Status != "Active" || session.EndedAt.Valid {
		t.Errorf("expected the session to stay Active, got status=%q endedAt=%v", session.Status, session.EndedAt)
	}
}

// TestReconcileRejectsDuplicateItemIDs mirrors Create's duplicate guard: one
// id twice means two conflicting final states for one row, and the second flip
// would hit the CheckedOut compare-and-swap on a row the first already freed.
func TestReconcileRejectsDuplicateItemIDs(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 10); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	sessionID := createSessionForItems(t, router, cookie, "item-1")

	rec := postSessionJSON(t, router, cookie, "/api/sessions/"+sessionID+"/reconcile", map[string]any{
		"items": []map[string]any{
			{"itemId": "item-1", "quantity": 6},
			{"itemId": "item-1", "quantity": 0},
		},
	})
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for duplicate item ids, got %d: %s", rec.Code, rec.Body.String())
	}
	item := getItem(t, queries, "item-1")
	if item.VaultState != "CheckedOut" || item.Quantity != 10 {
		t.Errorf("expected a rejected reconcile to write nothing, got state=%q qty=%d", item.VaultState, item.Quantity)
	}
}

func TestActiveSessionReturns404WhenNoneExists(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodGet, "/api/players/me/sessions/active?gameId=minecraft", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusNotFound {
		t.Fatalf("expected 404 with no active session, got %d: %s", rec.Code, rec.Body.String())
	}
}

// TestCreateSessionRejectsSecondActiveSessionForSameGame is the regression
// test for issue #63: creating a second checkout session for the same
// (player, game) while the first is still Active must not succeed, even when
// the second selection is a wholly different, unclaimed set of items that
// would otherwise pass every per-item check on its own. Before this fix, both
// checkouts succeeded and the vault ended up with two concurrent Active
// sessions for one (player, game); the first one — unheartbeated, because the
// mod only tracks the one session it thinks is active — would eventually be
// swept to Abandoned by reconcile.SweepAbandonedSessions and have its items
// permanently Locked, with no code path that ever clears Locked.
func TestCreateSessionRejectsSecondActiveSessionForSameGame(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-1", player.ID); err != nil {
		t.Fatalf("seeding item-1: %v", err)
	}
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-2", player.ID); err != nil {
		t.Fatalf("seeding item-2: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	firstSessionID := createSessionForItems(t, router, cookie, "item-1")

	body, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": []string{"item-2"}})
	req := httptest.NewRequest(http.MethodPost, "/api/sessions", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusConflict {
		t.Fatalf("expected 409 for a second active session, got %d: %s", rec.Code, rec.Body.String())
	}
	var got struct {
		Error string `json:"error"`
		ID    string `json:"id"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("decoding 409 body %q: %v", rec.Body.String(), err)
	}
	if got.ID != firstSessionID {
		t.Errorf("expected 409 body to carry the existing session id %q, got %+v", firstSessionID, got)
	}
	if got.Error == "" {
		t.Errorf("expected a non-empty error message in the 409 body, got %+v", got)
	}

	// The rejected request must not have checked out item-2.
	item2 := getItem(t, queries, "item-2")
	if item2.VaultState != "Stored" {
		t.Errorf("expected item-2 to stay Stored after a rejected second checkout, got %q", item2.VaultState)
	}

	// Exactly one Active session for this player+game, read straight from
	// SQL rather than through the API.
	var activeCount int
	if err := sqlDB.QueryRow(
		`SELECT COUNT(*) FROM checkout_sessions WHERE player_id = ? AND game_id = ? AND status = 'Active'`,
		player.ID, "minecraft",
	).Scan(&activeCount); err != nil {
		t.Fatalf("counting active sessions: %v", err)
	}
	if activeCount != 1 {
		t.Fatalf("expected exactly 1 active session after the rejected second checkout, got %d", activeCount)
	}
}

// TestCreateSessionSameSelectionRemains400NotConflict pins the distinction
// between the two rejection reasons issue #63 calls out: resubmitting the
// exact same item selection while a session is Active is *not* this bug's
// trigger — the item is simply no longer Stored — and must keep failing with
// the existing 400 rather than being shadowed by the new active-session 409.
func TestCreateSessionSameSelectionRemains400NotConflict(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-1", player.ID); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	createSessionForItems(t, router, cookie, "item-1")

	body, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": []string{"item-1"}})
	req := httptest.NewRequest(http.MethodPost, "/api/sessions", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for re-submitting the same item selection, got %d: %s", rec.Code, rec.Body.String())
	}

	item := getItem(t, queries, "item-1")
	if item.VaultState != "CheckedOut" {
		t.Errorf("expected item-1 to stay CheckedOut from the first session, got %q", item.VaultState)
	}
}

// TestCreateSessionAllowedAfterPriorSessionReconciled proves the 409 only
// fires for a genuinely Active session: once the prior session reaches
// Reconciled through the normal claim flow, the player must still be able to
// check out again for the same game.
func TestCreateSessionAllowedAfterPriorSessionReconciled(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-1", player.ID); err != nil {
		t.Fatalf("seeding item-1: %v", err)
	}
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-2", player.ID); err != nil {
		t.Fatalf("seeding item-2: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	firstSessionID := createSessionForItems(t, router, cookie, "item-1")
	reconcileRec := postSessionJSON(t, router, cookie, "/api/sessions/"+firstSessionID+"/reconcile", map[string]any{
		"items": []map[string]any{},
	})
	if reconcileRec.Code != http.StatusOK {
		t.Fatalf("reconciling first session: expected 200, got %d: %s", reconcileRec.Code, reconcileRec.Body.String())
	}
	if session := getCheckoutSession(t, queries, firstSessionID); session.Status != "Reconciled" {
		t.Fatalf("expected first session Reconciled, got %q", session.Status)
	}

	body, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": []string{"item-2"}})
	req := httptest.NewRequest(http.MethodPost, "/api/sessions", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 creating a new session after the prior one reconciled, got %d: %s", rec.Code, rec.Body.String())
	}

	item2 := getItem(t, queries, "item-2")
	if item2.VaultState != "CheckedOut" {
		t.Errorf("expected item-2 to be CheckedOut, got %q", item2.VaultState)
	}
}

// TestCreateSessionAllowedAfterPriorSessionAbandoned mirrors the Reconciled
// case for the sweep path: once the prior session is Abandoned, a new
// checkout for the same (player, game) must not be permanently blocked by it.
func TestCreateSessionAllowedAfterPriorSessionAbandoned(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-1", player.ID); err != nil {
		t.Fatalf("seeding item-1: %v", err)
	}
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-2", player.ID); err != nil {
		t.Fatalf("seeding item-2: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	firstSessionID := createSessionForItems(t, router, cookie, "item-1")
	if _, err := sqlDB.Exec(`UPDATE checkout_sessions SET status = 'Abandoned' WHERE id = ?`, firstSessionID); err != nil {
		t.Fatalf("marking first session Abandoned: %v", err)
	}

	body, _ := json.Marshal(map[string]any{"gameId": "minecraft", "itemIds": []string{"item-2"}})
	req := httptest.NewRequest(http.MethodPost, "/api/sessions", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 creating a new session after the prior one was abandoned, got %d: %s", rec.Code, rec.Body.String())
	}

	item2 := getItem(t, queries, "item-2")
	if item2.VaultState != "CheckedOut" {
		t.Errorf("expected item-2 to be CheckedOut, got %q", item2.VaultState)
	}
}

// An item only checks out into the game it came from, even when the other
// game's import rules would accept its category.
func TestCheckoutToAnotherGameIsRefused(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 5); err != nil {
		t.Fatalf("seeding item: %v", err)
	}
	if _, err := sqlDB.Exec(`INSERT INTO import_rules (id, game_id, category, allowed) VALUES ('rule-stardew', 'stardew', 'Material', 1)`); err != nil {
		t.Fatalf("seeding rule: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	rec := postSessionJSON(t, router, cookie, "/api/sessions", map[string]any{"gameId": "stardew", "itemIds": []string{"item-1"}})
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400, got %d: %s", rec.Code, rec.Body.String())
	}
	if item := getItem(t, queries, "item-1"); item.VaultState != "Stored" {
		t.Fatalf("expected the item to stay Stored, got %q", item.VaultState)
	}

	rec = postSessionJSON(t, router, cookie, "/api/games/stardew/eligibility", nil)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got []eligibilityResult
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("decoding %q: %v", rec.Body.String(), err)
	}
	if len(got) != 1 || got[0].Eligible || got[0].Reason != "from another game" {
		t.Fatalf("expected one result refused as from another game, got %+v", got)
	}
}

func TestEvaluateEligibilitySubcategoryLists(t *testing.T) {
	list := func(s string) sql.NullString { return sql.NullString{String: s, Valid: true} }
	coal := models.CanonicalItem{ID: "a", OriginGame: "minecraft", Category: "Material", Subcategory: "Coal", Tier: 1}
	cases := []struct {
		name  string
		allow sql.NullString
		deny  sql.NullString
		want  bool
	}{
		{"no lists", sql.NullString{}, sql.NullString{}, true},
		{"on the allow list", list(`["Coal"]`), sql.NullString{}, true},
		{"not on the allow list", list(`["Iron"]`), sql.NullString{}, false},
		{"empty allow list", list(`[]`), sql.NullString{}, false},
		{"on the deny list", sql.NullString{}, list(`["Coal"]`), false},
		{"not on the deny list", sql.NullString{}, list(`["Iron"]`), true},
		{"unreadable allow list", list(`Coal`), sql.NullString{}, false},
		{"unreadable deny list", sql.NullString{}, list(`Coal`), false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			rules := []db.ImportRule{{GameID: "minecraft", Category: "Material", Allowed: 1,
				SubcategoryAllowlistJson: tc.allow, SubcategoryDenylistJson: tc.deny}}
			if got := evaluateEligibility(coal, "minecraft", rules); got.Eligible != tc.want {
				t.Errorf("expected eligible=%v, got %+v", tc.want, got)
			}
		})
	}
}
