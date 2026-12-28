package api

import (
	"bytes"
	"encoding/json"
	"math"
	"net/http"
	"net/http/httptest"
	"slices"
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

// ---------------------------------------------------------------------------
// Issue #75 item 1: boundary/hostile-input coverage for the import endpoint,
// completing the shared hostile-input pass shop_test.go's own new section
// (search "Issue #75 item 1") runs for Buy/Sell/SellDirect.
// ---------------------------------------------------------------------------

// TestImportClampsNonPositiveItemQuantityToOne documents (rather than
// exercises a guard against) a real asymmetry the issue asked this pass to
// surface either way: unlike Buy/Sell/SellDirect, which all reject a
// zero/negative quantity outright with a 400, importOne's own `if quantity <
// 1 { quantity = 1 }` (itemsimport.go) silently mints a single unit instead
// of refusing the item or rejecting the request. That is a deliberate
// per-item degrade -- consistent with this endpoint's own established
// "rejected list, not a hard failure" convention for a single bad item in an
// otherwise fine batch -- but it is a materially different policy from the
// other three handlers' hard rejection, worth pinning explicitly rather than
// leaving as an unstated difference between them. A client bug that sends a
// negative quantity (rather than a hostile one) would otherwise silently
// mint 1 unit instead of surfacing the bug via a 400.
func TestImportClampsNonPositiveItemQuantityToOne(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	cookie := seedSession(t, sessions, player.ID)

	for _, tc := range []struct {
		name     string
		quantity int64
		nativeID string
	}{
		{"zero", 0, "minecraft:cobblestone"},
		{"negative", -5, "minecraft:coal"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			body, _ := json.Marshal(map[string]any{
				"gameId": "minecraft",
				"items":  []map[string]any{{"nativeItemId": tc.nativeID, "quantity": tc.quantity}},
			})
			req := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader(body))
			req.AddCookie(cookie)
			rec := httptest.NewRecorder()
			router.ServeHTTP(rec, req)

			if rec.Code != http.StatusOK {
				t.Fatalf("expected 200 (a clamp, not a rejection), got %d: %s", rec.Code, rec.Body.String())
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
				t.Fatalf("expected 1 imported item and no rejection, got imported=%v rejected=%v", got.Imported, got.Rejected)
			}
			if got.Imported[0].Quantity != 1 {
				t.Errorf("expected a non-positive requested quantity to clamp to 1, got %d", got.Imported[0].Quantity)
			}
		})
	}
}

// TestImportRejectsMalformedAndWrongTypedJSONBodies is the import endpoint's
// half of the malformed-JSON pass shop_test.go's
// TestBuySellSellDirectRejectMalformedAndWrongTypedJSONBodies runs for
// Buy/Sell/SellDirect: Import's own `json.NewDecoder(r.Body).Decode(&req)`
// (itemsimport.go) already folded a decode failure into a 400, but nothing
// had ever driven that branch directly, for either the outer request or a
// wrong-typed field nested inside one of its items.
func TestImportRejectsMalformedAndWrongTypedJSONBodies(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	cookie := seedSession(t, sessions, player.ID)

	cases := []struct {
		name string
		body string
	}{
		{"not-json", `not json at all`},
		{"truncated", `{"gameId":"minecraft","items":[`},
		{"items-is-a-string", `{"gameId":"minecraft","items":"not an array"}`},
		{"item-quantity-is-a-string", `{"gameId":"minecraft","items":[{"nativeItemId":"minecraft:coal","quantity":"five"}]}`},
		{"item-quantity-is-an-object", `{"gameId":"minecraft","items":[{"nativeItemId":"minecraft:coal","quantity":{}}]}`},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			req := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader([]byte(c.body)))
			req.AddCookie(cookie)
			rec := httptest.NewRecorder()
			router.ServeHTTP(rec, req)
			if rec.Code != http.StatusBadRequest {
				t.Fatalf("expected 400, got %d: %s", rec.Code, rec.Body.String())
			}
		})
	}

	items, err := queries.ListItemsByOwner(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("ListItemsByOwner: %v", err)
	}
	if len(items) != 0 {
		t.Fatalf("no rejected request should have minted anything, got %d item(s)", len(items))
	}
}

// The tier is capped at 10, but the enchantments must be stored as the item has
// them: a claim rebuilds the item from these tags, so a capped level is a level
// the player loses for good.
func TestImportKeepsRealEnchantLevelsWhileTierStaysCapped(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal(map[string]any{
		"gameId": "minecraft",
		"items": []map[string]any{
			{
				"nativeItemId":      "minecraft:netherite_sword",
				"quantity":          1,
				"currentDurability": 2031,
				"maxDurability":     2031,
				"enchantments": []map[string]any{
					{"id": "sharpness", "level": 5}, {"id": "unbreaking", "level": 3},
					{"id": "mending", "level": 1}, {"id": "looting", "level": 100000},
				},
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
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if len(got.Imported) != 1 {
		t.Fatalf("expected 1 imported item, got %d (rejected: %v)", len(got.Imported), got.Rejected)
	}
	if got.Imported[0].Tier != 10 {
		t.Errorf("expected tier 10, got %d", got.Imported[0].Tier)
	}
	want := []string{"enchant:sharpness:5", "enchant:unbreaking:3", "enchant:mending:1", "enchant:looting:255"}
	if !slices.Equal(got.Imported[0].Tags, want) {
		t.Errorf("tags: got %v, want %v", got.Imported[0].Tags, want)
	}
}

// ---------------------------------------------------------------------------
// Issue #110: maxImportItems, the item-count cap on a single import request.
// ---------------------------------------------------------------------------

// TestImportRejectsRequestOverItemCountCap is the regression test for
// maxImportItems: a request whose items array is longer than the cap must be
// rejected outright, with a clear message, before any item in it is
// processed -- unlike a single bad item (unsupported item, over-ceiling
// quantity, ...), which this handler degrades into the per-item rejected
// list, an over-cap batch is a request-level problem, so it gets a
// request-level 400 and mints nothing at all, not even the items that would
// otherwise have been fine on their own.
func TestImportRejectsRequestOverItemCountCap(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 100})
	cookie := seedSession(t, sessions, player.ID)

	items := make([]map[string]any, maxImportItems+1)
	for i := range items {
		items[i] = map[string]any{"nativeItemId": "minecraft:cobblestone", "quantity": 1}
	}
	body, _ := json.Marshal(map[string]any{"gameId": "minecraft", "items": items})
	req := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for a request over maxImportItems, got %d: %s", rec.Code, rec.Body.String())
	}
	if got := countOwnedItems(t, sqlDB, player.ID); got != 0 {
		t.Fatalf("a rejected over-cap request must not mint anything, found %d row(s)", got)
	}
}

// TestImportAtItemCountCapSucceeds is the boundary half of the fix: a
// request with exactly maxImportItems items must still be processed
// normally, not swept up by the new cap.
func TestImportAtItemCountCapSucceeds(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 100})
	cookie := seedSession(t, sessions, player.ID)

	items := make([]map[string]any, maxImportItems)
	for i := range items {
		items[i] = map[string]any{"nativeItemId": "minecraft:cobblestone", "quantity": 1}
	}
	body, _ := json.Marshal(map[string]any{"gameId": "minecraft", "items": items})
	req := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 at the item-count cap, got %d: %s", rec.Code, rec.Body.String())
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
	if len(got.Imported) != maxImportItems || len(got.Rejected) != 0 {
		t.Fatalf("expected %d imported entries and no rejections, got imported=%d rejected=%v", maxImportItems, len(got.Imported), got.Rejected)
	}
	// All maxImportItems requests are the same stackable cobblestone, so they
	// merge into a single growing row (see TestImportStackableResourceMergesIntoOneRow)
	// -- the last entry's cumulative quantity should reflect the full total.
	if last := got.Imported[len(got.Imported)-1].Quantity; last != maxImportItems {
		t.Errorf("expected final cumulative quantity %d, got %d", maxImportItems, last)
	}
}

type previewResponse struct {
	Results []importVerdict `json:"results"`
}

func postPreview(t *testing.T, router http.Handler, cookie *http.Cookie, items []map[string]any) previewResponse {
	t.Helper()
	body, _ := json.Marshal(map[string]any{"gameId": "minecraft", "items": items})
	req := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import/preview", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got previewResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("decoding preview: %v", err)
	}
	return got
}

// Issue #118: the preview has to give the same verdicts a real import would,
// including capacity running out partway through a batch, and write nothing.
func TestImportPreviewCountsCapacityAcrossTheBatchAndWritesNothing(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 1})
	cookie := seedSession(t, sessions, player.ID)

	got := postPreview(t, router, cookie, []map[string]any{
		{"nativeItemId": "minecraft:not_a_real_item", "quantity": 1},
		{"nativeItemId": "minecraft:diamond_sword", "quantity": 1},
		{"nativeItemId": "minecraft:iron_sword", "quantity": 1},
		{"nativeItemId": "minecraft:coal", "quantity": economy.MaxTradeQuantity + 1},
	})

	want := []importVerdict{
		{Index: 0, NativeItemID: "minecraft:not_a_real_item", Reason: "unsupported item"},
		{Index: 1, NativeItemID: "minecraft:diamond_sword", Accepted: true},
		{Index: 2, NativeItemID: "minecraft:iron_sword", Reason: "vault full"},
		{Index: 3, NativeItemID: "minecraft:coal", Reason: "quantity too large"},
	}
	if !slices.Equal(got.Results, want) {
		t.Errorf("verdicts:\n got %+v\nwant %+v", got.Results, want)
	}
	items, err := queries.ListItemsByOwner(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("listing items: %v", err)
	}
	if len(items) != 0 {
		t.Errorf("preview must write nothing, found %d items", len(items))
	}
}

func TestImportPreviewLeavesAnExistingStackUntouched(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	cookie := seedSession(t, sessions, player.ID)

	coal := []map[string]any{{"nativeItemId": "minecraft:coal", "quantity": 10}}
	body, _ := json.Marshal(map[string]any{"gameId": "minecraft", "items": coal})
	req := httptest.NewRequest(http.MethodPost, "/api/players/me/items/import", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("seeding import: %d %s", rec.Code, rec.Body.String())
	}

	got := postPreview(t, router, cookie, coal)
	if len(got.Results) != 1 || !got.Results[0].Accepted {
		t.Fatalf("expected coal to be accepted, got %+v", got.Results)
	}
	items, err := queries.ListItemsByOwner(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("listing items: %v", err)
	}
	if len(items) != 1 || items[0].Quantity != 10 {
		t.Errorf("preview must not stack onto the existing row, got %+v", items)
	}
}

func TestImportClampsOutOfRangeDurability(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	cookie := seedSession(t, sessions, player.ID)

	for _, tc := range []struct {
		name    string
		current int64
		want    float64
	}{
		{"above the maximum", 5000, 1},
		{"negative", -5, 0},
		{"in range", 500, 0.5},
	} {
		t.Run(tc.name, func(t *testing.T) {
			rec := postSessionJSON(t, router, cookie, "/api/players/me/items/import", map[string]any{
				"gameId": "minecraft",
				"items": []map[string]any{{
					"nativeItemId": "minecraft:diamond_sword", "quantity": 1,
					"currentDurability": tc.current, "maxDurability": 1000,
				}},
			})
			if rec.Code != http.StatusOK {
				t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
			}
			var got struct {
				Imported []struct {
					Stats struct {
						Durability *float64 `json:"durability"`
					} `json:"stats"`
				} `json:"imported"`
			}
			if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
				t.Fatalf("decoding response %q: %v", rec.Body.String(), err)
			}
			if len(got.Imported) != 1 || got.Imported[0].Stats.Durability == nil {
				t.Fatalf("expected 1 imported item with a durability, got %s", rec.Body.String())
			}
			if d := *got.Imported[0].Stats.Durability; d != tc.want {
				t.Errorf("durability = %v, want %v", d, tc.want)
			}
		})
	}
}

// A failed catalog lookup is a server error, not a verdict on the item.
func TestImportReturns500ForGenuineDriverFailureOnCatalogLookup(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	cookie := seedSession(t, sessions, player.ID)
	if _, err := sqlDB.Exec(`DROP TABLE game_item_mappings`); err != nil {
		t.Fatalf("dropping game_item_mappings to simulate a driver failure: %v", err)
	}

	for _, path := range []string{"/api/players/me/items/import", "/api/players/me/items/import/preview"} {
		rec := postSessionJSON(t, router, cookie, path, map[string]any{
			"gameId": "minecraft",
			"items":  []map[string]any{{"nativeItemId": "minecraft:coal", "quantity": 1}},
		})
		if rec.Code != http.StatusInternalServerError {
			t.Errorf("%s: expected 500, got %d: %s", path, rec.Code, rec.Body.String())
		}
	}
}

// Merging into a stack takes no slot, so it must work in a full vault, and the
// preview must agree with the import.
func TestImportStacksIntoAFullVault(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 1})
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 10); err != nil {
		t.Fatalf("seeding stored coal: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	items := []map[string]any{
		{"nativeItemId": "minecraft:coal", "quantity": 5},
		{"nativeItemId": "minecraft:cobblestone", "quantity": 5},
	}
	want := []importVerdict{
		{Index: 0, NativeItemID: "minecraft:coal", Accepted: true},
		{Index: 1, NativeItemID: "minecraft:cobblestone", Reason: "vault full"},
	}
	if got := postPreview(t, router, cookie, items); !slices.Equal(got.Results, want) {
		t.Errorf("verdicts:\n got %+v\nwant %+v", got.Results, want)
	}

	rec := postSessionJSON(t, router, cookie, "/api/players/me/items/import", map[string]any{"gameId": "minecraft", "items": items})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got struct {
		Rejected []importRejection `json:"rejected"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("decoding response %q: %v", rec.Body.String(), err)
	}
	if len(got.Rejected) != 1 || got.Rejected[0].NativeItemID != "minecraft:cobblestone" || got.Rejected[0].Reason != "vault full" {
		t.Errorf("expected only the cobblestone refused as vault full, got %+v", got.Rejected)
	}
	if quantity := getItem(t, queries, "item-1").Quantity; quantity != 15 {
		t.Errorf("stack quantity = %d, want 15", quantity)
	}
	if n := countOwnedItems(t, sqlDB, player.ID); n != 1 {
		t.Errorf("expected no new row, found %d rows", n)
	}
}

// The same shape imported from two games stays two rows, because a row checks
// out only to the game it came from.
func TestImportDoesNotStackAcrossGames(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25})
	cookie := seedSession(t, sessions, player.ID)
	// A stardew item with the same category, subcategory and tier as
	// minecraft:coal.
	if _, err := sqlDB.Exec(`INSERT INTO game_item_mappings (id, game_id, native_item_id, category, subcategory, base_tier)
		SELECT 'mapping-stardew', 'stardew', '(O)382', category, subcategory, base_tier
		FROM game_item_mappings WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:coal'`); err != nil {
		t.Fatalf("seeding mapping: %v", err)
	}
	if _, err := sqlDB.Exec(`INSERT INTO import_rules (id, game_id, category, allowed) VALUES ('rule-stardew', 'stardew', 'Material', 1)`); err != nil {
		t.Fatalf("seeding rule: %v", err)
	}

	for gameID, nativeID := range map[string]string{"minecraft": "minecraft:coal", "stardew": "(O)382"} {
		rec := postSessionJSON(t, router, cookie, "/api/players/me/items/import", map[string]any{
			"gameId": gameID,
			"items":  []map[string]any{{"nativeItemId": nativeID, "quantity": 3}},
		})
		if rec.Code != http.StatusOK {
			t.Fatalf("importing from %s: expected 200, got %d: %s", gameID, rec.Code, rec.Body.String())
		}
	}

	if count := countOwnedItems(t, sqlDB, player.ID); count != 2 {
		t.Fatalf("expected one row per game, got %d rows", count)
	}
}

// A checked-out stack from another game is not one an import could have stacked
// onto, so it does not let a full vault take a row past its limit.
func TestImportIntoAFullVaultIgnoresAnotherGamesCheckedOutStack(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 1})
	// One Stored row fills the vault. The coal stack that is out belongs to
	// another game.
	if _, err := sqlDB.Exec(insertStoredDiamondSword, "item-1", player.ID); err != nil {
		t.Fatalf("seeding sword: %v", err)
	}
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-2", player.ID, 10); err != nil {
		t.Fatalf("seeding coal: %v", err)
	}
	if _, err := sqlDB.Exec(`UPDATE canonical_items SET origin_game = 'stardew', vault_state = 'CheckedOut' WHERE id = 'item-2'`); err != nil {
		t.Fatalf("moving coal to another game: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	rec := postSessionJSON(t, router, cookie, "/api/players/me/items/import", map[string]any{
		"gameId": "minecraft",
		"items":  []map[string]any{{"nativeItemId": "minecraft:coal", "quantity": 5}},
	})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got struct {
		Rejected []importRejection `json:"rejected"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("decoding response %q: %v", rec.Body.String(), err)
	}
	if len(got.Rejected) != 1 || got.Rejected[0].Reason != "vault full" {
		t.Errorf("expected the coal refused as vault full, got %+v", got.Rejected)
	}
}
