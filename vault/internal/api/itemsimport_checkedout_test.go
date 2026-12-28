package api

import (
	"encoding/json"
	"net/http"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// An adapter previews, removes the stack from the game, then imports. If the
// stack the preview matched is checked out in between, a full vault must still
// take the import, or the removed items are gone.
func TestImportIntoAFullVaultAfterTheStackWasCheckedOut(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 1})
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 10); err != nil {
		t.Fatalf("seeding stored coal: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	coal := []map[string]any{{"nativeItemId": "minecraft:coal", "quantity": 5}}

	if got := postPreview(t, router, cookie, coal); len(got.Results) != 1 || !got.Results[0].Accepted {
		t.Fatalf("preview before checkout: expected coal accepted, got %+v", got.Results)
	}
	createSessionForItems(t, router, cookie, "item-1")

	// Twice: the second import joins the row the first one made.
	for range 2 {
		rec := postSessionJSON(t, router, cookie, "/api/players/me/items/import", map[string]any{"gameId": "minecraft", "items": coal})
		if rec.Code != http.StatusOK {
			t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
		}
		var got struct {
			Rejected []importRejection `json:"rejected"`
		}
		if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
			t.Fatalf("decoding response %q: %v", rec.Body.String(), err)
		}
		if len(got.Rejected) != 0 {
			t.Fatalf("expected the import to be accepted, got rejections %+v", got.Rejected)
		}
	}

	if quantity := getItem(t, queries, "item-1").Quantity; quantity != 10 {
		t.Errorf("checked-out stack quantity = %d, want 10", quantity)
	}
	stored, err := queries.ListItemsByOwnerAndVaultState(t.Context(), db.ListItemsByOwnerAndVaultStateParams{OwnerID: player.ID, VaultState: "Stored"})
	if err != nil {
		t.Fatalf("listing items: %v", err)
	}
	if len(stored) != 1 || stored[0].Quantity != 10 {
		t.Errorf("expected one new stored stack of 10, got %+v", stored)
	}
}

// A preview happens while the items are still in the game, so it can refuse
// them safely: a full vault whose matching stack is already checked out has no
// room to offer. A different item is refused by the import as well.
func TestFullVaultStillRefusesWhenTheStackIsAlreadyCheckedOut(t *testing.T) {
	router, sessions, queries, sqlDB := newTestRouter(t)
	player, _ := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 1})
	if _, err := sqlDB.Exec(insertStoredCoalStack, "item-1", player.ID, 10); err != nil {
		t.Fatalf("seeding stored coal: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	createSessionForItems(t, router, cookie, "item-1")

	got := postPreview(t, router, cookie, []map[string]any{{"nativeItemId": "minecraft:coal", "quantity": 5}})
	if len(got.Results) != 1 || got.Results[0].Reason != "vault full" {
		t.Errorf("preview: expected coal refused as vault full, got %+v", got.Results)
	}

	rec := postSessionJSON(t, router, cookie, "/api/players/me/items/import", map[string]any{
		"gameId": "minecraft",
		"items":  []map[string]any{{"nativeItemId": "minecraft:cobblestone", "quantity": 5}},
	})
	var imported struct {
		Rejected []importRejection `json:"rejected"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &imported); err != nil {
		t.Fatalf("decoding response %q: %v", rec.Body.String(), err)
	}
	if len(imported.Rejected) != 1 || imported.Rejected[0].Reason != "vault full" {
		t.Errorf("expected cobblestone refused as vault full, got %+v", imported.Rejected)
	}
	if n := countOwnedItems(t, sqlDB, player.ID); n != 1 {
		t.Errorf("expected no new row, found %d rows", n)
	}
}
