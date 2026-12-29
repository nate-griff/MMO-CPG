package api

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

func readMods(t *testing.T, router http.Handler, path string, cookie *http.Cookie) []modSettingResponse {
	t.Helper()
	req := httptest.NewRequest(http.MethodGet, path, nil)
	if cookie != nil {
		req.AddCookie(cookie)
	}
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("GET %s: %d %s", path, rec.Code, rec.Body)
	}
	var mods []modSettingResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &mods); err != nil {
		t.Fatalf("decoding %s: %v", path, err)
	}
	return mods
}

func blockedByID(mods []modSettingResponse) map[string]bool {
	out := map[string]bool{}
	for _, mod := range mods {
		out[mod.ID] = mod.Blocked
	}
	return out
}

func TestAdminUnblocksAndBlocksAListedMod(t *testing.T) {
	router, sessions, queries := newTestAdminRouter(t, map[string]struct{}{"discord-admin": {}})
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-admin", Username: "admin"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)
	post := func(path string) int {
		req := httptest.NewRequest(http.MethodPost, path, nil)
		req.AddCookie(cookie)
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, req)
		return rec.Code
	}
	// What the adapter reads, served by the player router from the same database.
	public := NewRouter(Dependencies{Auth: nil, Sessions: sessions, Queries: queries})

	mods := readMods(t, router, "/admin/mods/stardew", cookie)
	if len(mods) != len(refusedMods["stardew"]) {
		t.Fatalf("expected %d mods, got %d", len(refusedMods["stardew"]), len(mods))
	}
	for _, mod := range mods {
		if !mod.Blocked || mod.Name == "" || mod.Reason == "" {
			t.Errorf("expected a blocked mod with a name and reason, got %+v", mod)
		}
	}

	// Twice, and in another case: both are the same mod.
	for _, path := range []string{"/admin/mods/stardew/DLX.QuickSave/unblock", "/admin/mods/stardew/dlx.quicksave/unblock"} {
		if code := post(path); code != http.StatusOK {
			t.Fatalf("POST %s: %d", path, code)
		}
	}
	blocked := blockedByID(readMods(t, public, "/api/mods/stardew", nil))
	if blocked["DLX.QuickSave"] || !blocked["Omegasis.SaveAnywhere"] {
		t.Fatalf("only Quick Save should be unblocked: %v", blocked)
	}

	if code := post("/admin/mods/stardew/DLX.QuickSave/block"); code != http.StatusOK {
		t.Fatalf("block: %d", code)
	}
	if !blockedByID(readMods(t, public, "/api/mods/stardew", nil))["DLX.QuickSave"] {
		t.Fatal("Quick Save should be blocked again")
	}

	for _, path := range []string{"/admin/mods/stardew/some.OtherMod/unblock", "/admin/mods/minecraft/DLX.QuickSave/unblock"} {
		if code := post(path); code != http.StatusNotFound {
			t.Errorf("POST %s: expected 404, got %d", path, code)
		}
	}
	if got := readMods(t, router, "/admin/mods/minecraft", cookie); len(got) != 0 {
		t.Errorf("Minecraft has no list, got %v", got)
	}
}

func TestOnlyAnAdminChangesMods(t *testing.T) {
	router, sessions, queries := newTestAdminRouter(t, map[string]struct{}{"discord-admin": {}})
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-regular", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}

	for _, test := range []struct {
		cookie *http.Cookie
		want   int
	}{{nil, http.StatusUnauthorized}, {seedSession(t, sessions, player.ID), http.StatusForbidden}} {
		req := httptest.NewRequest(http.MethodPost, "/admin/mods/stardew/DLX.QuickSave/unblock", nil)
		if test.cookie != nil {
			req.AddCookie(test.cookie)
		}
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, req)
		if rec.Code != test.want {
			t.Errorf("expected %d, got %d", test.want, rec.Code)
		}
	}
	if unblocked, err := queries.ListUnblockedMods(t.Context(), "stardew"); err != nil || len(unblocked) != 0 {
		t.Fatalf("nothing should be unblocked: %v %v", unblocked, err)
	}
}
