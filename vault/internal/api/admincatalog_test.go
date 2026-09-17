package api

import (
	"bytes"
	"encoding/json"
	"fmt"
	"math"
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

// TestAdminCatalogReplaceRejectsOutOfRangeBaseTier is issue #108's API-layer
// fix: ComputeTier's capRemainder arithmetic ((10 - baseTier) * 2) assumes a
// bounded baseTier, and near math.MinInt64 that multiplication can wrap
// before the tier-10 clamp ever runs. baseTier is admin-only input (never
// player-reachable), but a value outside [1, 10] is nonsensical for this
// game's fixed 10-tier economy regardless of the overflow risk, so Replace
// rejects it outright at the API boundary rather than only hardening the
// arithmetic against it. Each case also confirms Replace's all-or-nothing
// contract holds for a rejection, mirroring
// TestAdminShopReplaceRejectsNegativePrices: the seeded mappings survive
// untouched and the bad row is never written.
func TestAdminCatalogReplaceRejectsOutOfRangeBaseTier(t *testing.T) {
	cases := []struct {
		name     string
		baseTier int64
	}{
		{"zero", 0},
		{"negative", -1},
		{"far below range", math.MinInt64},
		{"above range", 11},
		{"far above range", math.MaxInt64},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			router, sessions, queries := newTestAdminRouter(t, map[string]struct{}{"discord-admin": {}})
			player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-admin", Username: "tester"})
			if err != nil {
				t.Fatalf("CreatePlayer: %v", err)
			}
			cookie := seedSession(t, sessions, player.ID)

			body, _ := json.Marshal([]map[string]any{
				{"nativeItemId": "minecraft:cursed_item", "category": "Material", "subcategory": "Cursed", "baseTier": tc.baseTier},
			})
			req := httptest.NewRequest(http.MethodPut, "/admin/game-item-mappings/minecraft", bytes.NewReader(body))
			req.AddCookie(cookie)
			rec := httptest.NewRecorder()
			router.ServeHTTP(rec, req)
			if rec.Code != http.StatusBadRequest {
				t.Fatalf("expected 400 for baseTier=%d, got %d: %s", tc.baseTier, rec.Code, rec.Body.String())
			}

			listReq := httptest.NewRequest(http.MethodGet, "/admin/game-item-mappings/minecraft", nil)
			listReq.AddCookie(cookie)
			listRec := httptest.NewRecorder()
			router.ServeHTTP(listRec, listReq)
			if listRec.Code != http.StatusOK {
				t.Fatalf("expected 200 listing after a rejected replace, got %d: %s", listRec.Code, listRec.Body.String())
			}
			var got []struct {
				NativeItemID string `json:"nativeItemId"`
			}
			if err := json.Unmarshal(listRec.Body.Bytes(), &got); err != nil {
				t.Fatalf("unmarshal: %v", err)
			}
			if len(got) == 0 {
				t.Fatal("expected the seeded mappings to survive a rejected Replace, got none")
			}
			for _, m := range got {
				if m.NativeItemID == "minecraft:cursed_item" {
					t.Fatal("expected the rejected out-of-range mapping to never be written")
				}
			}
		})
	}
}

// TestAdminCatalogReplaceAcceptsBoundaryBaseTiers confirms the [1, 10] range
// check is inclusive on both ends -- 1 and 10 are both real, meaningful tiers
// in this game's economy and must not be rejected alongside the genuinely
// nonsensical values TestAdminCatalogReplaceRejectsOutOfRangeBaseTier covers.
func TestAdminCatalogReplaceAcceptsBoundaryBaseTiers(t *testing.T) {
	for _, baseTier := range []int64{1, 10} {
		t.Run(fmt.Sprintf("baseTier=%d", baseTier), func(t *testing.T) {
			router, sessions, queries := newTestAdminRouter(t, map[string]struct{}{"discord-admin": {}})
			player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-admin", Username: "tester"})
			if err != nil {
				t.Fatalf("CreatePlayer: %v", err)
			}
			cookie := seedSession(t, sessions, player.ID)

			body, _ := json.Marshal([]map[string]any{
				{"nativeItemId": "minecraft:custom_item", "category": "Material", "subcategory": "Custom", "baseTier": baseTier},
			})
			req := httptest.NewRequest(http.MethodPut, "/admin/game-item-mappings/minecraft", bytes.NewReader(body))
			req.AddCookie(cookie)
			rec := httptest.NewRecorder()
			router.ServeHTTP(rec, req)
			if rec.Code != http.StatusOK {
				t.Fatalf("expected 200 for boundary baseTier=%d, got %d: %s", baseTier, rec.Code, rec.Body.String())
			}
		})
	}
}
