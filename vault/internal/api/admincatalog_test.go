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

// adminReplaceEndpoints covers the two full-replace admin endpoints, which
// share one concurrency check (issue #112).
var adminReplaceEndpoints = []struct {
	name, path string
	row        func(name string) map[string]any
}{
	{
		name: "catalog", path: "/admin/game-item-mappings/minecraft",
		row: func(name string) map[string]any {
			return map[string]any{"nativeItemId": "minecraft:" + name, "category": "Material", "subcategory": name, "baseTier": 1}
		},
	},
	{
		name: "shop", path: "/admin/shop/minecraft",
		row: func(name string) map[string]any {
			return map[string]any{"category": "Material", "subcategory": name, "sellPrice": 1, "buyPrice": 2}
		},
	},
}

// newAdminRequester returns a function that sends requests as a logged-in
// admin. An empty ifMatch leaves the header out.
func newAdminRequester(t *testing.T) func(method, path, ifMatch string, body any) *httptest.ResponseRecorder {
	t.Helper()
	router, sessions, queries := newTestAdminRouter(t, map[string]struct{}{"discord-admin": {}})
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-admin", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	return func(method, path, ifMatch string, body any) *httptest.ResponseRecorder {
		t.Helper()
		encoded, err := json.Marshal(body)
		if err != nil {
			t.Fatalf("marshal: %v", err)
		}
		req := httptest.NewRequest(method, path, bytes.NewReader(encoded))
		req.AddCookie(cookie)
		if ifMatch != "" {
			req.Header.Set("If-Match", ifMatch)
		}
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, req)
		return rec
	}
}

// listedNames decodes a List response into each row's subcategory.
func listedNames(t *testing.T, rec *httptest.ResponseRecorder) []string {
	t.Helper()
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 listing, got %d: %s", rec.Code, rec.Body.String())
	}
	var rows []map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &rows); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	names := make([]string, 0, len(rows))
	for _, row := range rows {
		names = append(names, fmt.Sprint(row["subcategory"]))
	}
	return names
}

func TestAdminReplaceRejectsStaleIfMatch(t *testing.T) {
	for _, ep := range adminReplaceEndpoints {
		t.Run(ep.name, func(t *testing.T) {
			send := newAdminRequester(t)
			loaded := send(http.MethodGet, ep.path, "", nil).Header().Get("ETag")
			if loaded == "" {
				t.Fatal("expected the listing to carry an ETag")
			}

			first := send(http.MethodPut, ep.path, loaded, []map[string]any{ep.row("First")})
			if first.Code != http.StatusOK {
				t.Fatalf("expected the first save to succeed, got %d: %s", first.Code, first.Body.String())
			}
			second := send(http.MethodPut, ep.path, loaded, []map[string]any{ep.row("Second")})
			if second.Code != http.StatusConflict {
				t.Fatalf("expected 409 for a save from an old copy, got %d: %s", second.Code, second.Body.String())
			}

			names := listedNames(t, send(http.MethodGet, ep.path, "", nil))
			if len(names) != 1 || names[0] != "First" {
				t.Fatalf("expected the first save to survive untouched, got %v", names)
			}
		})
	}
}

// TestAdminReplaceReturnsETagForNextSave covers one admin saving twice without
// reloading: the PUT's own ETag has to match what a fresh GET would return.
func TestAdminReplaceReturnsETagForNextSave(t *testing.T) {
	for _, ep := range adminReplaceEndpoints {
		t.Run(ep.name, func(t *testing.T) {
			send := newAdminRequester(t)
			loaded := send(http.MethodGet, ep.path, "", nil).Header().Get("ETag")

			// Sent out of name order, since List sorts what it returns.
			first := send(http.MethodPut, ep.path, loaded, []map[string]any{ep.row("Zinc"), ep.row("Amber")})
			if first.Code != http.StatusOK {
				t.Fatalf("expected 200, got %d: %s", first.Code, first.Body.String())
			}
			saved := first.Header().Get("ETag")
			if saved == "" || saved == loaded {
				t.Fatalf("expected a new ETag after a change, got %q (was %q)", saved, loaded)
			}
			if listed := send(http.MethodGet, ep.path, "", nil).Header().Get("ETag"); listed != saved {
				t.Fatalf("expected the PUT's ETag %q to match the listing's %q", saved, listed)
			}

			second := send(http.MethodPut, ep.path, saved, []map[string]any{ep.row("Second")})
			if second.Code != http.StatusOK {
				t.Fatalf("expected the next save to succeed, got %d: %s", second.Code, second.Body.String())
			}
		})
	}
}

func TestAdminReplaceIfMatchForms(t *testing.T) {
	cases := []struct {
		name    string
		ifMatch func(etag string) string
		want    int
	}{
		{"absent overwrites", func(string) string { return "" }, http.StatusOK},
		{"wildcard", func(string) string { return "*" }, http.StatusOK},
		{"weakened by a proxy", func(etag string) string { return "W/" + etag }, http.StatusOK},
		{"one of several", func(etag string) string { return `"other", ` + etag }, http.StatusOK},
		{"unknown", func(string) string { return `"other"` }, http.StatusConflict},
	}
	for _, ep := range adminReplaceEndpoints {
		for _, tc := range cases {
			t.Run(ep.name+"/"+tc.name, func(t *testing.T) {
				send := newAdminRequester(t)
				etag := send(http.MethodGet, ep.path, "", nil).Header().Get("ETag")
				rec := send(http.MethodPut, ep.path, tc.ifMatch(etag), []map[string]any{ep.row("Custom")})
				if rec.Code != tc.want {
					t.Fatalf("expected %d, got %d: %s", tc.want, rec.Code, rec.Body.String())
				}
			})
		}
	}
}

func TestAdminReplaceRejectsUnusableRows(t *testing.T) {
	catalogPath, shopPath := adminReplaceEndpoints[0].path, adminReplaceEndpoints[1].path
	mapping := func(nativeID, subcategory string) map[string]any {
		return map[string]any{"nativeItemId": nativeID, "category": "Material", "subcategory": subcategory, "baseTier": 1}
	}
	listing := adminReplaceEndpoints[1].row
	cases := []struct {
		name, path string
		body       any
	}{
		{"catalog null body", catalogPath, nil},
		{"catalog blank native id", catalogPath, []map[string]any{mapping(" ", "Custom")}},
		{"catalog blank subcategory", catalogPath, []map[string]any{mapping("minecraft:a", "")}},
		{"catalog repeated native id", catalogPath, []map[string]any{mapping("minecraft:a", "One"), mapping("minecraft:a", "Two")}},
		{"catalog repeated names", catalogPath, []map[string]any{mapping("minecraft:a", "One"), mapping("minecraft:b", "One")}},
		{"shop null body", shopPath, nil},
		{"shop blank subcategory", shopPath, []map[string]any{listing("")}},
		{"shop repeated subcategory", shopPath, []map[string]any{listing("One"), listing("One")}},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			send := newAdminRequester(t)
			before := send(http.MethodGet, tc.path, "", nil).Header().Get("ETag")
			rec := send(http.MethodPut, tc.path, "", tc.body)
			if rec.Code != http.StatusBadRequest {
				t.Fatalf("expected 400, got %d: %s", rec.Code, rec.Body.String())
			}
			if after := send(http.MethodGet, tc.path, "", nil).Header().Get("ETag"); after != before {
				t.Fatal("expected a rejected replace to change nothing")
			}
		})
	}
}
