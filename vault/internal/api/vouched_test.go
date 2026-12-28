package api

import (
	"database/sql"
	"fmt"
	"net/http"
	"testing"
	"time"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// newVouchedFixture has player-1 with a funded wallet and room in the vault,
// linked to a game by token and signed in to the dashboard by cookie.
func newVouchedFixture(t *testing.T) (router http.Handler, queries *db.Queries, sqlDB *sql.DB, token string, cookie *http.Cookie) {
	t.Helper()
	router, sessions, queries, sqlDB := newTestRouter(t)
	seedPlayer(t, queries, "player-1")
	if _, err := queries.CreateWallet(t.Context(), "player-1"); err != nil {
		t.Fatalf("CreateWallet: %v", err)
	}
	if _, err := queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: "player-1", Slots: 25}); err != nil {
		t.Fatalf("CreateVaultCapacity: %v", err)
	}
	if _, err := sqlDB.Exec(`UPDATE wallets SET balance = 1000000`); err != nil {
		t.Fatalf("funding wallet: %v", err)
	}
	token, _ = seedToken(t, queries, "player-1")
	return router, queries, sqlDB, token, seedSession(t, sessions, "player-1")
}

func post(t *testing.T, router http.Handler, path, body, token string, cookie *http.Cookie) {
	t.Helper()
	if rec := do(router, http.MethodPost, path, body, token, cookie); rec.Code != http.StatusOK {
		t.Fatalf("%s: expected 200, got %d: %s", path, rec.Code, rec.Body.String())
	}
}

// seedVouchedCoal stores a coal stack vouched for by vouchedBy.
func seedVouchedCoal(t *testing.T, sqlDB *sql.DB, id, vouchedBy string, quantity int64, createdAt time.Time) {
	t.Helper()
	insertStoredCoalStackAt(t, sqlDB, id, "player-1", quantity, createdAt)
	if _, err := sqlDB.Exec(`UPDATE canonical_items SET vouched_by = ? WHERE id = ?`, vouchedBy, id); err != nil {
		t.Fatalf("setting vouched_by: %v", err)
	}
}

// coalByVoucher returns how much coal the vault holds, by who vouched for it,
// and fails if one voucher has more than one row.
func coalByVoucher(t *testing.T, queries *db.Queries) map[string]int64 {
	t.Helper()
	items, err := queries.ListItemsByOwner(t.Context(), "player-1")
	if err != nil {
		t.Fatalf("ListItemsByOwner: %v", err)
	}
	got := map[string]int64{}
	for _, item := range items {
		if _, dup := got[item.VouchedBy]; dup {
			t.Errorf("more than one row vouched for by %q", item.VouchedBy)
		}
		got[item.VouchedBy] = item.Quantity
	}
	return got
}

func wantCoal(t *testing.T, queries *db.Queries, want map[string]int64) {
	t.Helper()
	if got := coalByVoucher(t, queries); fmt.Sprint(got) != fmt.Sprint(want) {
		t.Errorf("coal by voucher = %v, want %v", got, want)
	}
}

// wantTransaction checks the player's only transaction with this reason.
func wantTransaction(t *testing.T, sqlDB *sql.DB, reason, want string) {
	t.Helper()
	var got string
	if err := sqlDB.QueryRow(`SELECT vouched_by FROM wallet_transactions WHERE reason = ?`, reason).Scan(&got); err != nil {
		t.Fatalf("reading the %s transaction: %v", reason, err)
	}
	if got != want {
		t.Errorf("%s transaction vouched_by = %q, want %q", reason, got, want)
	}
}

const importOneCoal = `{"gameId":"minecraft","items":[{"nativeItemId":"minecraft:coal","quantity":1}]}`

func TestImportRecordsClient(t *testing.T) {
	router, queries, _, token, _ := newVouchedFixture(t)
	post(t, router, "/api/players/me/items/import", importOneCoal, token, nil)
	wantCoal(t, queries, map[string]int64{"client": 1})
}

func TestStacksDoNotMixVouching(t *testing.T) {
	router, queries, sqlDB, token, _ := newVouchedFixture(t)
	seedVouchedCoal(t, sqlDB, "server-coal", "server:s1", 10, time.Now().UTC())

	post(t, router, "/api/players/me/items/import", importOneCoal, token, nil)
	wantCoal(t, queries, map[string]int64{"server:s1": 10, "client": 1})

	// The same voucher still stacks.
	post(t, router, "/api/players/me/items/import", importOneCoal, token, nil)
	wantCoal(t, queries, map[string]int64{"server:s1": 10, "client": 2})
}

func TestShopBuyIsVouchedByTheVault(t *testing.T) {
	router, queries, sqlDB, token, _ := newVouchedFixture(t)
	// A purchase from before vouched_by existed, which the migration left as
	// 'client'.
	seedVouchedCoal(t, sqlDB, "old-purchase", "client", 5, time.Now().UTC())
	if _, err := sqlDB.Exec(`UPDATE canonical_items SET origin_item_id = 'shop:Coal'`); err != nil {
		t.Fatalf("setting origin: %v", err)
	}

	post(t, router, "/api/shop/minecraft/buy", `{"subcategory":"Coal","quantity":2}`, token, nil)
	wantCoal(t, queries, map[string]int64{"client": 5, "vault": 2})
	wantTransaction(t, sqlDB, "shop_buy", "vault")
}

func TestSaleCoinsTakeTheLeastTrustedRow(t *testing.T) {
	now := time.Now().UTC()
	for _, tc := range []struct {
		name     string
		rows     []string // oldest first, 10 coal each
		quantity int
		want     string
	}{
		{"vault then client", []string{"vault", "client"}, 15, "client"},
		{"client then vault", []string{"client", "vault"}, 15, "client"},
		{"vault then server", []string{"vault", "server:s1"}, 15, "server:s1"},
		{"server then client", []string{"server:s1", "client"}, 15, "client"},
		{"vault only", []string{"vault"}, 5, "vault"},
		{"client row not reached", []string{"vault", "client"}, 10, "vault"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			router, _, sqlDB, token, _ := newVouchedFixture(t)
			for i, vouchedBy := range tc.rows {
				seedVouchedCoal(t, sqlDB, fmt.Sprintf("row-%d", i), vouchedBy, 10, now.Add(time.Duration(i-10)*time.Hour))
			}
			post(t, router, "/api/shop/minecraft/sell", fmt.Sprintf(`{"subcategory":"Coal","quantity":%d}`, tc.quantity), token, nil)
			wantTransaction(t, sqlDB, "shop_sell", tc.want)
		})
	}
}

func TestOtherCoinsRecordWhoVouched(t *testing.T) {
	router, _, sqlDB, token, cookie := newVouchedFixture(t)
	post(t, router, "/api/shop/minecraft/sell-direct", `{"nativeItemId":"minecraft:coal","quantity":1}`, token, nil)
	wantTransaction(t, sqlDB, "shop_sell_direct", "client")
	post(t, router, "/api/players/me/vault-capacity/purchase", "", "", cookie)
	wantTransaction(t, sqlDB, "slot_purchase", "vault")
}

func TestReconcileCannotRepairAnItem(t *testing.T) {
	for _, route := range []string{"heartbeat", "reconcile"} {
		t.Run(route, func(t *testing.T) {
			router, queries, sqlDB, token, cookie := newVouchedFixture(t)
			if _, err := sqlDB.Exec(insertStoredDiamondSwordWithStats, "item-1", "player-1", `{"durability":0.5}`); err != nil {
				t.Fatalf("seeding item: %v", err)
			}
			sessionID := createSessionForItems(t, router, cookie, "item-1")

			post(t, router, "/api/sessions/"+sessionID+"/"+route, `{"items":[{"itemId":"item-1","durability":1.0}]}`, token, nil)
			if got := getItem(t, queries, "item-1").StatsJson; got != `{"durability":0.5}` {
				t.Errorf("stats after reporting full durability = %s, want 0.5 kept", got)
			}
		})
	}
}
