package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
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
