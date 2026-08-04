package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

func TestAdminCatalogListReturnsSeededMappings(t *testing.T) {
	router, sessions, queries := newTestAdminRouter(t, map[string]struct{}{"discord-admin": {}})
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-admin", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodGet, "/admin/game-item-mappings/minecraft", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got []struct {
		NativeItemID string `json:"nativeItemId"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if len(got) == 0 {
		t.Fatal("expected seeded mappings, got none")
	}
}

func TestAdminCatalogReplaceOverwritesRows(t *testing.T) {
	router, sessions, queries := newTestAdminRouter(t, map[string]struct{}{"discord-admin": {}})
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-admin", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	body, _ := json.Marshal([]map[string]any{
		{"nativeItemId": "minecraft:custom_item", "category": "Material", "subcategory": "Custom", "baseTier": 1},
	})
	req := httptest.NewRequest(http.MethodPut, "/admin/game-item-mappings/minecraft", bytes.NewReader(body))
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}

	listReq := httptest.NewRequest(http.MethodGet, "/admin/game-item-mappings/minecraft", nil)
	listReq.AddCookie(cookie)
	listRec := httptest.NewRecorder()
	router.ServeHTTP(listRec, listReq)
	var got []struct {
		NativeItemID string `json:"nativeItemId"`
	}
	if err := json.Unmarshal(listRec.Body.Bytes(), &got); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if len(got) != 1 || got[0].NativeItemID != "minecraft:custom_item" {
		t.Fatalf("expected replace to fully overwrite rows, got %+v", got)
	}
}
