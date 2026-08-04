package api

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"net/http"
	"net/http/httptest"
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
		VALUES (?, ?, 'Trinket', 'Amulet', 1, '{}', 'other', 'other:amulet', '[]', 'Stored')`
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
		{"allowed under max tier", models.CanonicalItem{ID: "a", Category: "Weapon", Tier: 7}, true, ""},
		{"allowed exactly at max tier", models.CanonicalItem{ID: "b", Category: "Weapon", Tier: 10}, true, ""},
		{"allowed over max tier", models.CanonicalItem{ID: "c", Category: "Weapon", Tier: 11}, false, "tier too high"},
		{"rule present but disallowed", models.CanonicalItem{ID: "d", Category: "Armor", Tier: 1}, false, "category not accepted"},
		{"allowed with no max tier", models.CanonicalItem{ID: "e", Category: "Tool", Tier: 9999}, true, ""},
		{"no rule row at all", models.CanonicalItem{ID: "f", Category: "Trinket", Tier: 1}, false, "category not accepted"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got := evaluateEligibility(tc.item, rules)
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
	got := evaluateEligibility(models.CanonicalItem{ID: "a", Category: "Weapon", Tier: 1}, nil)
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
		VALUES (?, ?, 'Trinket', 'Amulet', 1, '{}', 'other', 'other:amulet', '[]', 'Stored')`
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
