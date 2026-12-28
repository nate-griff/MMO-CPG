package api

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// Adapter conformance: the vault's half of the Phase 1.1 adapter requirements
// (docs/superpowers/specs/2026-12-28-adapter-requirements-design.md), run over
// HTTP with a linked adapter token and no game. Each test is named for the rule
// it supports.
//
// Passing says that the vault answers as the rules assume for that game's
// catalog. It does not say that an adapter follows the rules: what an adapter
// does inside the game still needs its own tests. See
// docs/adapter-conformance.md for what is not covered.
//
// To check a new game, add its migration (catalog rows, import rules, shop
// prices) and then add it to conformanceGames.

type conformanceGame struct {
	id      string
	tool    string // a native id with durability, in an accepted category
	toolMax int64  // the tool's full durability
	stack   string // a stackable native id, in an accepted category
	other   string // a second accepted native id, for a game without tools
	sellAs  string // the stack's shop subcategory
	enchant string // any enchantment id the game can report
	seed    func(t *testing.T, sqlDB *sql.DB)
}

var conformanceGames = []conformanceGame{
	{
		id: "minecraft", tool: "minecraft:diamond_sword", toolMax: 1561,
		stack: "minecraft:coal", sellAs: "Coal", enchant: "minecraft:sharpness",
	},
	{
		// A made-up game, to show that nothing here depends on Minecraft.
		id: "conformance", tool: "conformance:blade", toolMax: 200,
		stack: "conformance:ore", sellAs: "Coal", enchant: "conformance:keen",
		seed: seedConformanceGame,
	},
	{
		// Crops only: no tools, so nothing to wear or enchant.
		id: "stardew", stack: "(O)24", other: "(O)190", sellAs: "Parsnip",
	},
}

// second is an accepted item other than the stack: the game's tool if it has one.
func (g conformanceGame) second() string {
	if g.tool != "" {
		return g.tool
	}
	return g.other
}

func seedConformanceGame(t *testing.T, sqlDB *sql.DB) {
	t.Helper()
	for _, stmt := range []string{
		`INSERT INTO import_rules (id, game_id, category, allowed, max_tier) VALUES
			('conf-weapon', 'conformance', 'Weapon', 1, 10),
			('conf-material', 'conformance', 'Material', 1, 10)`,
		`INSERT INTO game_item_mappings (id, game_id, native_item_id, category, subcategory, base_tier, material, max_durability) VALUES
			('conf-blade', 'conformance', 'conformance:blade', 'Weapon', 'Sword', 4, 'Iron', 200),
			('conf-ore', 'conformance', 'conformance:ore', 'Material', 'Coal', 1, 'Coal', NULL)`,
		`INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price) VALUES
			('conf-shop-ore', 'conformance', 'Material', 'Coal', 1, 2)`,
	} {
		if _, err := sqlDB.Exec(stmt); err != nil {
			t.Fatalf("seeding the made-up game: %v", err)
		}
	}
}

// forEachGame runs a rule once per game, each on a fresh vault.
func forEachGame(t *testing.T, rule func(t *testing.T, a *adapterClient)) {
	for _, game := range conformanceGames {
		t.Run(game.id, func(t *testing.T) { rule(t, newAdapterClient(t, game)) })
	}
}

// adapterClient is an adapter that has linked to a vault. It can only do what
// its bearer token allows.
type adapterClient struct {
	t      *testing.T
	game   conformanceGame
	router http.Handler
	sqlDB  *sql.DB
	q      *db.Queries
	cookie *http.Cookie
	token  string
}

func newAdapterClient(t *testing.T, game conformanceGame) *adapterClient {
	t.Helper()
	router, sessions, queries, sqlDB := newTestRouter(t)
	if game.seed != nil {
		game.seed(t, sqlDB)
	}
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "d-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	if _, err := queries.CreateWallet(t.Context(), player.ID); err != nil {
		t.Fatalf("CreateWallet: %v", err)
	}
	if _, err := queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25}); err != nil {
		t.Fatalf("CreateVaultCapacity: %v", err)
	}
	a := &adapterClient{t: t, game: game, router: router, sqlDB: sqlDB, q: queries, cookie: seedSession(t, sessions, player.ID)}

	code := a.startLink()
	a.confirmLink(code)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, pollRequest(code))
	var link struct {
		Token string `json:"token"`
	}
	a.decode(rec, http.StatusOK, &link)
	if link.Token == "" {
		t.Fatal("linking gave no token")
	}
	a.token = link.Token
	return a
}

func (a *adapterClient) startLink() string {
	a.t.Helper()
	rec := httptest.NewRecorder()
	body, _ := json.Marshal(map[string]string{"gameId": a.game.id})
	a.router.ServeHTTP(rec, httptest.NewRequest(http.MethodPost, "/api/adapter/link/start", bytes.NewReader(body)))
	var started struct {
		Code string `json:"code"`
	}
	a.decode(rec, http.StatusOK, &started)
	return started.Code
}

func (a *adapterClient) confirmLink(code string) {
	a.t.Helper()
	body, _ := json.Marshal(map[string]string{"code": code})
	req := httptest.NewRequest(http.MethodPost, "/api/players/me/link-device", bytes.NewReader(body))
	req.AddCookie(a.cookie)
	rec := httptest.NewRecorder()
	a.router.ServeHTTP(rec, req)
	a.wantStatus(rec, http.StatusOK)
}

func (a *adapterClient) wantStatus(rec *httptest.ResponseRecorder, status int) {
	a.t.Helper()
	if rec.Code != status {
		a.t.Fatalf("expected %d, got %d: %s", status, rec.Code, rec.Body.String())
	}
}

func (a *adapterClient) decode(rec *httptest.ResponseRecorder, status int, out any) {
	a.t.Helper()
	a.wantStatus(rec, status)
	if err := json.Unmarshal(rec.Body.Bytes(), out); err != nil {
		a.t.Fatalf("decoding %q: %v", rec.Body.String(), err)
	}
}

func (a *adapterClient) do(method, path string, body any) *httptest.ResponseRecorder {
	a.t.Helper()
	var raw []byte
	if body != nil {
		var err error
		if raw, err = json.Marshal(body); err != nil {
			a.t.Fatalf("encoding body: %v", err)
		}
	}
	req := httptest.NewRequest(method, path, bytes.NewReader(raw))
	req.Header.Set("Authorization", "Bearer "+a.token)
	rec := httptest.NewRecorder()
	a.router.ServeHTTP(rec, req)
	return rec
}

type conformanceImport struct {
	Imported []struct {
		ID string `json:"id"`
	} `json:"imported"`
	Rejected []importRejection `json:"rejected"`
}

func (a *adapterClient) importBody(items ...map[string]any) map[string]any {
	return map[string]any{"gameId": a.game.id, "items": items}
}

func (a *adapterClient) importItems(items ...map[string]any) conformanceImport {
	a.t.Helper()
	var out conformanceImport
	a.decode(a.do(http.MethodPost, "/api/players/me/items/import", a.importBody(items...)), http.StatusOK, &out)
	return out
}

// importOneStack imports quantity of the game's stackable item and returns the
// vault's id for it.
func (a *adapterClient) importOneStack(quantity int) string {
	a.t.Helper()
	out := a.importItems(map[string]any{"nativeItemId": a.game.stack, "quantity": quantity})
	if len(out.Imported) != 1 {
		a.t.Fatalf("expected the stack to be imported, got %+v", out)
	}
	return out.Imported[0].ID
}

func (a *adapterClient) checkout(itemIDs ...string) string {
	a.t.Helper()
	var session struct {
		ID string `json:"id"`
	}
	a.decode(a.do(http.MethodPost, "/api/sessions", map[string]any{"gameId": a.game.id, "itemIds": itemIDs}), http.StatusOK, &session)
	return session.ID
}

func (a *adapterClient) claim(sessionID, claimID string) *httptest.ResponseRecorder {
	a.t.Helper()
	return a.do(http.MethodPost, "/api/sessions/"+sessionID+"/claim", map[string]string{"claimId": claimID})
}

func (a *adapterClient) claimed(itemIDs ...string) string {
	a.t.Helper()
	sessionID := a.checkout(itemIDs...)
	a.wantStatus(a.claim(sessionID, "claim-1"), http.StatusOK)
	return sessionID
}

func (a *adapterClient) reconcile(sessionID, claimID string, items ...map[string]any) *httptest.ResponseRecorder {
	a.t.Helper()
	if items == nil {
		items = []map[string]any{}
	}
	return a.do(http.MethodPost, "/api/sessions/"+sessionID+"/reconcile", map[string]any{"claimId": claimID, "items": items})
}

type conformanceSessionItem struct {
	Item struct {
		ID       string   `json:"id"`
		Quantity int64    `json:"quantity"`
		Tags     []string `json:"tags"`
	} `json:"item"`
	NativeItemID       string   `json:"nativeItemId"`
	DurabilityFraction *float64 `json:"durabilityFraction"`
}

func (a *adapterClient) sessionItems(sessionID string) []conformanceSessionItem {
	a.t.Helper()
	var session struct {
		Items []conformanceSessionItem `json:"items"`
	}
	a.decode(a.do(http.MethodGet, "/api/sessions/"+sessionID, nil), http.StatusOK, &session)
	return session.Items
}

func (a *adapterClient) wantItem(itemID, state string, quantity int64) {
	a.t.Helper()
	item := getItem(a.t, a.q, itemID)
	if item.VaultState != state || item.Quantity != quantity {
		a.t.Fatalf("expected %s with quantity %d, got %s with %d", state, quantity, item.VaultState, item.Quantity)
	}
}

func (a *adapterClient) wantItemCount(want int) {
	a.t.Helper()
	if got := countOwnedItems(a.t, a.sqlDB, "player-1"); got != want {
		a.t.Fatalf("expected %d vault items, got %d", want, got)
	}
}

func (a *adapterClient) exec(query string, args ...any) {
	a.t.Helper()
	if _, err := a.sqlDB.Exec(query, args...); err != nil {
		a.t.Fatalf("%s: %v", query, err)
	}
}

func TestConformanceCON1PreviewWritesNothingAndRefusesBeforeRemoval(t *testing.T) {
	forEachGame(t, func(t *testing.T, a *adapterClient) {
		a.exec(`UPDATE vault_capacities SET slots = 1`)
		body := a.importBody(
			map[string]any{"nativeItemId": a.game.second(), "quantity": 1},
			map[string]any{"nativeItemId": "nothing:here", "quantity": 1},
			map[string]any{"nativeItemId": a.game.stack, "quantity": 5},
		)
		var preview struct {
			Results []importVerdict `json:"results"`
		}
		a.decode(a.do(http.MethodPost, "/api/players/me/items/import/preview", body), http.StatusOK, &preview)
		if len(preview.Results) != 3 {
			t.Fatalf("expected one verdict per item, got %+v", preview.Results)
		}
		for i, want := range []bool{true, false, false} {
			if v := preview.Results[i]; v.Index != i || v.Accepted != want || (!want && v.Reason == "") {
				t.Errorf("verdict %d: expected accepted=%v with a reason when refused, got %+v", i, want, v)
			}
		}
		a.wantItemCount(0)
	})
}

func TestConformanceCON1ImportCanStillRefuseAfterPreview(t *testing.T) {
	forEachGame(t, func(t *testing.T, a *adapterClient) {
		a.exec(`UPDATE vault_capacities SET slots = 1`)
		body := a.importBody(map[string]any{"nativeItemId": a.game.second(), "quantity": 1})
		var preview struct {
			Results []importVerdict `json:"results"`
		}
		a.decode(a.do(http.MethodPost, "/api/players/me/items/import/preview", body), http.StatusOK, &preview)
		if len(preview.Results) != 1 || !preview.Results[0].Accepted {
			t.Fatalf("expected the tool to pass preview, got %+v", preview.Results)
		}

		a.importOneStack(5) // the vault fills after the preview

		out := a.importItems(map[string]any{"nativeItemId": a.game.second(), "quantity": 1})
		if len(out.Imported) != 0 || len(out.Rejected) != 1 || out.Rejected[0].NativeItemID != a.game.second() || out.Rejected[0].Reason == "" {
			t.Fatalf("expected a refusal naming the item and why, got %+v", out)
		}
	})
}

func TestConformanceCON2OnlyOneClientCanClaim(t *testing.T) {
	forEachGame(t, func(t *testing.T, a *adapterClient) {
		sessionID := a.checkout(a.importOneStack(5))
		var answer struct {
			Claimed bool `json:"claimed"`
		}
		a.decode(a.claim(sessionID, "claim-1"), http.StatusOK, &answer)
		if !answer.Claimed {
			t.Fatal("expected claimed: true")
		}
		a.wantStatus(a.claim(sessionID, "claim-2"), http.StatusConflict)
		a.wantStatus(a.claim("no-such-session", "claim-1"), http.StatusNotFound)
	})
}

func TestConformanceCON3OnlyReportedQuantitiesStayOut(t *testing.T) {
	forEachGame(t, func(t *testing.T, a *adapterClient) {
		t.Run("quantity 0 consumes the item", func(t *testing.T) {
			a := newAdapterClient(t, a.game)
			id := a.importOneStack(5)
			a.wantStatus(a.reconcile(a.claimed(id), "claim-1", map[string]any{"itemId": id, "quantity": 0}), http.StatusOK)
			a.wantItem(id, "Consumed", 0)
		})
		t.Run("an item left out returns in full", func(t *testing.T) {
			a := newAdapterClient(t, a.game)
			id := a.importOneStack(5)
			a.wantStatus(a.reconcile(a.claimed(id), "claim-1"), http.StatusOK)
			a.wantItem(id, "Stored", 5)
		})
		t.Run("an item with no quantity returns in full", func(t *testing.T) {
			a := newAdapterClient(t, a.game)
			id := a.importOneStack(5)
			a.wantStatus(a.reconcile(a.claimed(id), "claim-1", map[string]any{"itemId": id}), http.StatusOK)
			a.wantItem(id, "Stored", 5)
		})
	})
}

func TestConformanceCON4UnconfirmedItemIsLocked(t *testing.T) {
	forEachGame(t, func(t *testing.T, a *adapterClient) {
		id := a.importOneStack(5)
		a.wantStatus(a.reconcile(a.claimed(id), "claim-1", map[string]any{"itemId": id, "quantity": 0, "unconfirmed": true}), http.StatusOK)
		a.wantItem(id, "Locked", 5)
	})
}

func TestConformanceCON5WhatDidNotFitStaysInTheVault(t *testing.T) {
	forEachGame(t, func(t *testing.T, a *adapterClient) {
		id := a.importOneStack(5)
		a.wantStatus(a.reconcile(a.claimed(id), "claim-1", map[string]any{"itemId": id, "quantity": 2}), http.StatusOK)
		a.wantItem(id, "Stored", 2)
	})
}

// The silence timeouts themselves are tested in internal/reconcile.
func TestConformanceCON6NoHeartbeatAfterClose(t *testing.T) {
	forEachGame(t, func(t *testing.T, a *adapterClient) {
		id := a.importOneStack(5)
		sessionID := a.claimed(id)
		beat := map[string]any{"items": []map[string]any{{"itemId": id, "quantity": 5}}}
		a.wantStatus(a.do(http.MethodPost, "/api/sessions/"+sessionID+"/heartbeat", beat), http.StatusOK)
		a.wantStatus(a.reconcile(sessionID, "claim-1"), http.StatusOK)
		a.wantStatus(a.do(http.MethodPost, "/api/sessions/"+sessionID+"/heartbeat", beat), http.StatusNotFound)
	})
}

func TestConformanceCON7ReconcileAnswers(t *testing.T) {
	forEachGame(t, func(t *testing.T, a *adapterClient) {
		id := a.importOneStack(5)
		sessionID := a.claimed(id)

		// 409: another client holds the claim. 400: the report is wrong.
		a.wantStatus(a.reconcile(sessionID, "claim-2"), http.StatusConflict)
		a.wantStatus(a.reconcile(sessionID, "claim-1", map[string]any{"itemId": "not-in-session"}), http.StatusBadRequest)
		a.wantItem(id, "CheckedOut", 5)

		// 200, and a repeat is safe even if it says something else.
		a.wantStatus(a.reconcile(sessionID, "claim-1", map[string]any{"itemId": id, "quantity": 2}), http.StatusOK)
		a.wantStatus(a.reconcile(sessionID, "claim-1", map[string]any{"itemId": id, "quantity": 0}), http.StatusOK)
		a.wantItem(id, "Stored", 2)

		a.wantStatus(a.reconcile("no-such-session", "claim-1"), http.StatusNotFound)

		abandoned := a.claimed(id)
		a.exec(`UPDATE checkout_sessions SET status = 'Abandoned' WHERE id = ?`, abandoned)
		rec := a.reconcile(abandoned, "claim-1")
		a.wantStatus(rec, http.StatusConflict)
		if !strings.Contains(rec.Body.String(), "abandoned") {
			t.Errorf("expected the answer to say the session was abandoned, got %s", rec.Body.String())
		}
		var read struct {
			Status string `json:"status"`
		}
		a.decode(a.do(http.MethodGet, "/api/sessions/"+abandoned, nil), http.StatusOK, &read)
		if read.Status != "Abandoned" {
			t.Errorf("expected the session to read back as Abandoned, got %q", read.Status)
		}
	})
}

func TestConformanceCON9CheckedOutItemsCannotBeUsedTwice(t *testing.T) {
	forEachGame(t, func(t *testing.T, a *adapterClient) {
		id := a.importOneStack(5)
		out := a.importItems(map[string]any{"nativeItemId": a.game.second(), "quantity": 1})
		if len(out.Imported) != 1 {
			t.Fatalf("expected the tool to be imported, got %+v", out)
		}
		a.checkout(id)

		a.wantStatus(a.do(http.MethodPost, "/api/sessions", map[string]any{"gameId": a.game.id, "itemIds": []string{id}}), http.StatusBadRequest)
		a.wantStatus(a.do(http.MethodPost, "/api/sessions", map[string]any{"gameId": a.game.id, "itemIds": []string{out.Imported[0].ID}}), http.StatusConflict)
		sell := a.do(http.MethodPost, "/api/shop/"+a.game.id+"/sell", map[string]any{"subcategory": a.game.sellAs, "quantity": 1})
		if sell.Code < 400 || sell.Code >= 500 {
			t.Fatalf("expected selling a checked-out stack to be refused, got %d: %s", sell.Code, sell.Body.String())
		}
		a.wantItem(id, "CheckedOut", 5)
	})
}

func TestConformanceCON11And12ItemComesBackAsItWas(t *testing.T) {
	forEachGame(t, func(t *testing.T, a *adapterClient) {
		if a.game.tool == "" {
			t.Skip("this game has no tools to wear or enchant")
		}
		out := a.importItems(map[string]any{
			"nativeItemId": a.game.tool, "quantity": 1,
			"currentDurability": a.game.toolMax / 2, "maxDurability": a.game.toolMax,
			"enchantments": []map[string]any{{"id": a.game.enchant, "level": 3}},
		})
		if len(out.Imported) != 1 {
			t.Fatalf("expected the tool to be imported, got %+v", out)
		}
		id := out.Imported[0].ID

		for trip := 1; trip <= 2; trip++ {
			sessionID := a.claimed(id)
			items := a.sessionItems(sessionID)
			if len(items) != 1 || items[0].NativeItemID != a.game.tool {
				t.Fatalf("trip %d: expected %s back, got %+v", trip, a.game.tool, items)
			}
			wear := float64(a.game.toolMax/2) / float64(a.game.toolMax)
			if f := items[0].DurabilityFraction; f == nil {
				t.Errorf("trip %d: expected wear %v, got none", trip, wear)
			} else if *f != wear {
				t.Errorf("trip %d: expected wear %v, got %v", trip, wear, *f)
			}
			if want := "enchant:" + a.game.enchant + ":3"; !slices.Contains(items[0].Item.Tags, want) {
				t.Errorf("trip %d: expected tag %s, got %v", trip, want, items[0].Item.Tags)
			}
			a.wantStatus(a.reconcile(sessionID, "claim-1"), http.StatusOK)
		}
	})
}

func TestConformanceNET5OversizedRequestIsRefused(t *testing.T) {
	forEachGame(t, func(t *testing.T, a *adapterClient) {
		rec := a.do(http.MethodPost, "/api/players/me/items/import",
			a.importBody(map[string]any{"nativeItemId": strings.Repeat("x", 1<<20), "quantity": 1}))
		a.wantStatus(rec, http.StatusBadRequest)
		a.wantItemCount(0)
	})
}

// The vault's half of AUTH-7. Linking is the same for every game.
func TestConformanceAUTH7LinkCodes(t *testing.T) {
	a := newAdapterClient(t, conformanceGames[0]) // uses one of the burst of 5 starts
	poll := func(code string, status int) {
		t.Helper()
		rec := httptest.NewRecorder()
		a.router.ServeHTTP(rec, pollRequest(code))
		a.wantStatus(rec, status)
	}

	used := a.startLink()
	if len(used) < 16 {
		t.Errorf("expected at least 64 bits as hex, got %q", used)
	}
	a.confirmLink(used)
	poll(used, http.StatusOK)
	poll(used, http.StatusGone)

	expired := a.startLink()
	a.exec(`UPDATE device_links SET expires_at = '2000-01-01 00:00:00' WHERE code = ?`, expired)
	poll(expired, http.StatusGone)

	a.startLink()
	a.startLink() // fifth start
	rec := httptest.NewRecorder()
	a.router.ServeHTTP(rec, httptest.NewRequest(http.MethodPost, "/api/adapter/link/start", nil))
	a.wantStatus(rec, http.StatusTooManyRequests)
}
