package api

import (
	"bytes"
	"encoding/json"
	"math"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/economy"
)

func TestImportMintsCanonicalItemWithComputedTier(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items": []map[string]any{
			{
				"nativeItemId":      "minecraft:diamond_sword",
				"quantity":          1,
				"currentDurability": 1561,
				"maxDurability":     1561,
				"enchantments":      []map[string]any{{"id": "sharpness", "level": 5}, {"id": "unbreaking", "level": 3}},
			},
		},
	})
	req := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got struct {
		Imported []struct {
			Tier int64    `json:"tier"`
			Tags []string `json:"tags"`
		} `json:"imported"`
		Rejected []any `json:"rejected"`
	}
	json.Unmarshal(rec.Body.Bytes(), &got)
	if len(got.Imported) != 1 {
		t.Fatalf("expected 1 imported item, got %d (rejected: %v)", len(got.Imported), got.Rejected)
	}
	// baseTier 7 + floor((5+3)/2) = 11, capped at 10.
	if got.Imported[0].Tier != 10 {
		t.Errorf("expected tier 10, got %d", got.Imported[0].Tier)
	}
	hasSharpnessTag := false
	for _, tag := range got.Imported[0].Tags {
		if tag == "enchant:sharpness:5" {
			hasSharpnessTag = true
		}
	}
	if !hasSharpnessTag {
		t.Errorf("expected tags to include enchant:sharpness:5, got %v", got.Imported[0].Tags)
	}
}

func TestImportRejectsUnknownNativeItem(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items":  []map[string]any{{"nativeItemId": "minecraft:not_a_real_item", "quantity": 1}},
	})
	req := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	var got struct {
		Imported []any `json:"imported"`
		Rejected []struct {
			NativeItemID string `json:"nativeItemId"`
			Reason       string `json:"reason"`
		} `json:"rejected"`
	}
	json.Unmarshal(rec.Body.Bytes(), &got)
	if len(got.Imported) != 0 || len(got.Rejected) != 1 || got.Rejected[0].Reason != "unsupported item" {
		t.Fatalf("expected 1 rejection with reason 'unsupported item', got imported=%v rejected=%v", got.Imported, got.Rejected)
	}
}

func TestImportRejectsWhenVaultFull(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 0}) // no room
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items":  []map[string]any{{"nativeItemId": "minecraft:cobblestone", "quantity": 64}},
	})
	req := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	var got struct {
		Rejected []struct{ Reason string } `json:"rejected"`
	}
	json.Unmarshal(rec.Body.Bytes(), &got)
	if len(got.Rejected) != 1 || got.Rejected[0].Reason != "vault full" {
		t.Fatalf("expected rejection with reason 'vault full', got %+v", got.Rejected)
	}
}

func TestImportStackableResourceMergesIntoOneRow(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	cookie := seedSession(t, sessions, player.ID)

	// First import: cobblestone, quantity 20
	body1, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items": []map[string]any{
			{
				"nativeItemId": "minecraft:cobblestone",
				"quantity":     20,
			},
		},
	})
	req1 := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader(body1))
	req1.AddCookie(cookie)
	rec1 := httptest.NewRecorder()
	router.ServeHTTP(rec1, req1)

	if rec1.Code != http.StatusOK {
		t.Fatalf("first import failed: expected 200, got %d: %s", rec1.Code, rec1.Body.String())
	}
	var got1 struct {
		Imported []struct {
			ID       string `json:"id"`
			Quantity int64  `json:"quantity"`
		} `json:"imported"`
		Rejected []any `json:"rejected"`
	}
	json.Unmarshal(rec1.Body.Bytes(), &got1)
	if len(got1.Imported) != 1 {
		t.Fatalf("first import: expected 1 imported item, got %d (rejected: %v)", len(got1.Imported), got1.Rejected)
	}
	if got1.Imported[0].Quantity != 20 {
		t.Errorf("first import: expected quantity 20, got %d", got1.Imported[0].Quantity)
	}
	firstID := got1.Imported[0].ID

	// Second import: same cobblestone, quantity 20
	body2, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items": []map[string]any{
			{
				"nativeItemId": "minecraft:cobblestone",
				"quantity":     20,
			},
		},
	})
	req2 := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader(body2))
	req2.AddCookie(cookie)
	rec2 := httptest.NewRecorder()
	router.ServeHTTP(rec2, req2)

	if rec2.Code != http.StatusOK {
		t.Fatalf("second import failed: expected 200, got %d: %s", rec2.Code, rec2.Body.String())
	}
	var got2 struct {
		Imported []struct {
			ID       string `json:"id"`
			Quantity int64  `json:"quantity"`
		} `json:"imported"`
		Rejected []any `json:"rejected"`
	}
	json.Unmarshal(rec2.Body.Bytes(), &got2)
	if len(got2.Imported) != 1 {
		t.Fatalf("second import: expected 1 imported item, got %d (rejected: %v)", len(got2.Imported), got2.Rejected)
	}
	if got2.Imported[0].Quantity != 40 {
		t.Errorf("second import: expected quantity 40, got %d", got2.Imported[0].Quantity)
	}
	if got2.Imported[0].ID != firstID {
		t.Errorf("second import: expected same ID as first import, got %s vs %s", got2.Imported[0].ID, firstID)
	}
}

// TestImportRejectsQuantityOverCeilingWithoutMinting is issue #64's ceiling
// regression test: a per-item quantity above economy.MaxTradeQuantity must
// land in the rejected list with a clear reason, per itemsimport.go's own
// established per-item-degradation convention -- not abort the whole batch,
// and not 500 -- and must not mint or stack a canonical_items row.
func TestImportRejectsQuantityOverCeilingWithoutMinting(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items": []map[string]any{
			{"nativeItemId": "minecraft:coal", "quantity": economy.MaxTradeQuantity + 1},
		},
	})
	req := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 (a per-item rejection, not a request-level failure), got %d: %s", rec.Code, rec.Body.String())
	}
	var got struct {
		Imported []any `json:"imported"`
		Rejected []struct {
			NativeItemID string `json:"nativeItemId"`
			Reason       string `json:"reason"`
		} `json:"rejected"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("decoding response %q: %v", rec.Body.String(), err)
	}
	if len(got.Imported) != 0 || len(got.Rejected) != 1 || got.Rejected[0].Reason != "quantity too large" {
		t.Fatalf("expected 1 rejection with reason 'quantity too large', got imported=%v rejected=%v", got.Imported, got.Rejected)
	}
	if got := countOwnedItems(t, sqlDB, player.ID); got != 0 {
		t.Fatalf("an over-ceiling import must not mint anything, found %d row(s)", got)
	}
}

// TestImportRejectsOverCeilingQuantityWithoutStackingOntoExistingRow covers
// the "not stacked" half of the same fix: an over-ceiling item must not
// touch an existing Stored row for the same subcategory either.
func TestImportRejectsOverCeilingQuantityWithoutStackingOntoExistingRow(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-existing", player.ID, 10); err != nil {
		t.Fatalf("seeding existing coal stack: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	// The exact quantity from issue #64's reproduction: two imports of this
	// size used to stack into a negative quantity via unsigned int64
	// overflow. The ceiling must now reject it outright before the stacking
	// add is ever reached.
	body, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items": []map[string]any{
			{"nativeItemId": "minecraft:coal", "quantity": 9000000000000000000},
		},
	})
	req := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got struct {
		Rejected []struct{ Reason string } `json:"rejected"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("decoding response %q: %v", rec.Body.String(), err)
	}
	if len(got.Rejected) != 1 || got.Rejected[0].Reason != "quantity too large" {
		t.Fatalf("expected rejection with reason 'quantity too large', got %+v", got.Rejected)
	}

	existing := getItem(t, queries, "item-existing")
	if existing.Quantity != 10 {
		t.Fatalf("existing stack must be untouched by a rejected over-ceiling import, got quantity %d", existing.Quantity)
	}
}

// TestImportAtMaxTradeQuantitySucceeds is the boundary half of the fix: a
// legitimate large-but-reasonable import at the ceiling itself must still
// import normally, not be swept up by the new check.
func TestImportAtMaxTradeQuantitySucceeds(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items": []map[string]any{
			{"nativeItemId": "minecraft:cobblestone", "quantity": economy.MaxTradeQuantity},
		},
	})
	req := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got struct {
		Imported []struct {
			Quantity int64 `json:"quantity"`
		} `json:"imported"`
		Rejected []any `json:"rejected"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("decoding response %q: %v", rec.Body.String(), err)
	}
	if len(got.Imported) != 1 || len(got.Rejected) != 0 {
		t.Fatalf("expected a single successful import at the ceiling, got imported=%v rejected=%v", got.Imported, got.Rejected)
	}
	if got.Imported[0].Quantity != economy.MaxTradeQuantity {
		t.Errorf("expected imported quantity %d, got %d", economy.MaxTradeQuantity, got.Imported[0].Quantity)
	}
}

// TestImportStackingOverflowIsRejectedNotSilentlyWrapped is item 4's
// defensive backstop: even though the per-item ceiling should make this
// unreachable via a normal request, a stacking add that would overflow
// int64 (e.g. an existing row already at math.MaxInt64 from before this fix
// landed) must be logged and rejected as a genuine invariant violation, not
// silently wrapped into a negative stored quantity the way issue #64
// originally reproduced.
func TestImportStackingOverflowIsRejectedNotSilentlyWrapped(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	// A row already at math.MaxInt64 could only exist from data corrupted
	// before this fix landed (or, hypothetically, a bug elsewhere) -- seeded
	// directly here because the ceiling now makes reaching this state via
	// normal imports unreachable.
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-existing", player.ID, int64(math.MaxInt64)); err != nil {
		t.Fatalf("seeding existing coal stack: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items": []map[string]any{
			{"nativeItemId": "minecraft:coal", "quantity": 1},
		},
	})
	req := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500 for a stacking add that would overflow, got %d: %s", rec.Code, rec.Body.String())
	}

	existing := getItem(t, queries, "item-existing")
	if existing.Quantity != math.MaxInt64 {
		t.Fatalf("a rejected stacking overflow must leave the existing row untouched, got quantity %d (want %d, i.e. not wrapped negative)", existing.Quantity, int64(math.MaxInt64))
	}
}

func TestImportUnstackableItemNeverMerges(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	cookie := seedSession(t, sessions, player.ID)

	// Sword payload with specific durability/enchantments
	swordPayload := map[string]any{
		"nativeItemId":      "minecraft:diamond_sword",
		"quantity":          1,
		"currentDurability": 1561,
		"maxDurability":     1561,
		"enchantments":      []map[string]any{{"id": "sharpness", "level": 5}},
	}

	// First import: diamond_sword
	body1, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items": []map[string]any{
			swordPayload,
		},
	})
	req1 := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader(body1))
	req1.AddCookie(cookie)
	rec1 := httptest.NewRecorder()
	router.ServeHTTP(rec1, req1)

	if rec1.Code != http.StatusOK {
		t.Fatalf("first import failed: expected 200, got %d: %s", rec1.Code, rec1.Body.String())
	}
	var got1 struct {
		Imported []struct {
			ID       string `json:"id"`
			Quantity int64  `json:"quantity"`
		} `json:"imported"`
		Rejected []any `json:"rejected"`
	}
	json.Unmarshal(rec1.Body.Bytes(), &got1)
	if len(got1.Imported) != 1 {
		t.Fatalf("first import: expected 1 imported item, got %d (rejected: %v)", len(got1.Imported), got1.Rejected)
	}
	if got1.Imported[0].Quantity != 1 {
		t.Errorf("first import: expected quantity 1, got %d", got1.Imported[0].Quantity)
	}
	firstID := got1.Imported[0].ID

	// Second import: same payload
	body2, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items": []map[string]any{
			swordPayload,
		},
	})
	req2 := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader(body2))
	req2.AddCookie(cookie)
	rec2 := httptest.NewRecorder()
	router.ServeHTTP(rec2, req2)

	if rec2.Code != http.StatusOK {
		t.Fatalf("second import failed: expected 200, got %d: %s", rec2.Code, rec2.Body.String())
	}
	var got2 struct {
		Imported []struct {
			ID       string `json:"id"`
			Quantity int64  `json:"quantity"`
		} `json:"imported"`
		Rejected []any `json:"rejected"`
	}
	json.Unmarshal(rec2.Body.Bytes(), &got2)
	if len(got2.Imported) != 1 {
		t.Fatalf("second import: expected 1 imported item, got %d (rejected: %v)", len(got2.Imported), got2.Rejected)
	}
	if got2.Imported[0].Quantity != 1 {
		t.Errorf("second import: expected quantity 1, got %d", got2.Imported[0].Quantity)
	}
	if got2.Imported[0].ID == firstID {
		t.Errorf("second import: expected different ID than first import, both were %s", firstID)
	}
}
