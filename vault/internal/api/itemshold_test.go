package api

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/economy"
)

const holdPath = "/api/players/me/items/import/hold"

type holdResponse struct {
	Held []struct {
		ID         string `json:"id"`
		Quantity   int64  `json:"quantity"`
		VaultState string `json:"vaultState"`
	} `json:"held"`
	Rejected []importRejection `json:"rejected"`
}

func holdItems(t *testing.T, router http.Handler, cookie *http.Cookie, items ...map[string]any) holdResponse {
	t.Helper()
	rec := postSessionJSON(t, router, cookie, holdPath, map[string]any{"gameId": "minecraft", "items": items})
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got holdResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("decoding %q: %v", rec.Body.String(), err)
	}
	return got
}

// newHoldFixture has a player with a wallet, no free vault slots, and one
// Stored stack of 10 coal.
func newHoldFixture(t *testing.T) (http.Handler, *db.Queries, *http.Cookie) {
	t.Helper()
	router, sessions, queries, _ := newTestRouter(t)
	if _, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"}); err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	if _, err := queries.CreateWallet(t.Context(), "player-1"); err != nil {
		t.Fatalf("CreateWallet: %v", err)
	}
	if _, err := queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: "player-1", Slots: 1}); err != nil {
		t.Fatalf("CreateVaultCapacity: %v", err)
	}
	cookie := seedSession(t, sessions, "player-1")
	rec := postSessionJSON(t, router, cookie, "/api/players/me/items/import", map[string]any{
		"gameId": "minecraft", "items": []map[string]any{{"nativeItemId": "minecraft:coal", "quantity": 10}},
	})
	if rec.Code != http.StatusOK {
		t.Fatalf("seeding import: %d %s", rec.Code, rec.Body.String())
	}
	return router, queries, cookie
}

func TestHoldLocksTheItemEvenWhenTheVaultIsFull(t *testing.T) {
	router, queries, cookie := newHoldFixture(t)
	before, err := queries.GetWalletByPlayerID(t.Context(), "player-1")
	if err != nil {
		t.Fatalf("GetWalletByPlayerID: %v", err)
	}

	got := holdItems(t, router, cookie,
		map[string]any{"nativeItemId": "minecraft:coal", "quantity": 5},
		map[string]any{
			"nativeItemId": "minecraft:diamond_sword", "quantity": 1, "currentDurability": 100, "maxDurability": 1561,
			"enchantments": []map[string]any{{"id": "sharpness", "level": 5}},
		})
	if len(got.Held) != 2 || len(got.Rejected) != 0 {
		t.Fatalf("expected 2 held items, got %+v", got)
	}
	for _, held := range got.Held {
		if state := getItem(t, queries, held.ID).VaultState; state != "Locked" {
			t.Errorf("item %s is %s, want Locked", held.ID, state)
		}
	}
	if sword := getItem(t, queries, got.Held[1].ID); sword.TagsJson != `["enchant:sharpness:5"]` {
		t.Errorf("held sword lost its enchantments: %s", sword.TagsJson)
	}

	// The held coal is a row of its own, and the Stored stack is unchanged.
	items, err := queries.ListItemsByOwner(t.Context(), "player-1")
	if err != nil {
		t.Fatalf("ListItemsByOwner: %v", err)
	}
	var stored int64
	for _, item := range items {
		if item.VaultState == "Stored" {
			stored += item.Quantity
		}
	}
	if len(items) != 3 || stored != 10 {
		t.Errorf("got %d rows with %d stored, want 3 rows with 10 stored", len(items), stored)
	}
	after, err := queries.GetWalletByPlayerID(t.Context(), "player-1")
	if err != nil {
		t.Fatalf("GetWalletByPlayerID: %v", err)
	}
	if after.Balance != before.Balance {
		t.Errorf("holding an item changed the balance from %d to %d", before.Balance, after.Balance)
	}
}

func TestHeldItemCanBeReturnedByAnAdmin(t *testing.T) {
	router, queries, cookie := newHoldFixture(t)
	id := holdItems(t, router, cookie, map[string]any{"nativeItemId": "minecraft:coal", "quantity": 5}).Held[0].ID

	locked, err := queries.ListLockedItems(t.Context())
	if err != nil {
		t.Fatalf("ListLockedItems: %v", err)
	}
	if len(locked) != 1 || locked[0].ID != id || locked[0].CheckedOutToSessionID.Valid {
		t.Fatalf("expected only the held item, with no session, got %+v", locked)
	}
	if _, err := queries.ResolveLockedItem(t.Context(), db.ResolveLockedItemParams{ID: id, VaultState: "Stored"}); err != nil {
		t.Fatalf("ResolveLockedItem: %v", err)
	}
	if item := getItem(t, queries, id); item.VaultState != "Stored" || item.Quantity != 5 || item.CheckedOutToGameID.Valid {
		t.Errorf("unexpected item after return: %+v", item)
	}
}

func TestHoldRejectsWhatImportWouldAndCapsLockedItems(t *testing.T) {
	router, _, cookie := newHoldFixture(t)
	got := holdItems(t, router, cookie,
		map[string]any{"nativeItemId": "minecraft:not_a_real_item", "quantity": 1},
		map[string]any{"nativeItemId": "minecraft:coal", "quantity": economy.MaxTradeQuantity + 1})
	if len(got.Held) != 0 || len(got.Rejected) != 2 ||
		got.Rejected[0].Reason != "unsupported item" || got.Rejected[1].Reason != "quantity too large" {
		t.Fatalf("unexpected verdicts: %+v", got)
	}

	coal := map[string]any{"nativeItemId": "minecraft:coal", "quantity": 1}
	full := make([]map[string]any, maxHeldItems)
	for i := range full {
		full[i] = coal
	}
	if got := holdItems(t, router, cookie, full...); len(got.Held) != maxHeldItems {
		t.Fatalf("expected %d held, got %d (%+v)", maxHeldItems, len(got.Held), got.Rejected)
	}
	got = holdItems(t, router, cookie, coal)
	if len(got.Held) != 0 || len(got.Rejected) != 1 || got.Rejected[0].Reason != "too many locked items" {
		t.Errorf("expected the cap to refuse one more, got %+v", got)
	}
}

func TestHoldNeedsAPlayer(t *testing.T) {
	router, _, _ := newHoldFixture(t)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, httptest.NewRequest(http.MethodPost, holdPath, nil))
	if rec.Code != http.StatusUnauthorized {
		t.Errorf("expected 401, got %d", rec.Code)
	}
}

func TestRepeatedHoldLocksOnce(t *testing.T) {
	router, queries, cookie := newHoldFixture(t)
	body := map[string]any{"gameId": "minecraft", "items": []map[string]any{{"nativeItemId": "minecraft:coal", "quantity": 5}}}

	first := postKeyed(t, router, cookie, holdPath, testKey, body)
	second := postKeyed(t, router, cookie, holdPath, testKey, body)

	if first.Code != http.StatusOK || second.Code != http.StatusOK {
		t.Fatalf("expected 200 twice, got %d then %d: %s", first.Code, second.Code, second.Body.String())
	}
	locked, err := queries.ListLockedItems(t.Context())
	if err != nil {
		t.Fatalf("ListLockedItems: %v", err)
	}
	if len(locked) != 1 {
		t.Errorf("expected one held item after a repeat, got %d", len(locked))
	}
}
