package api

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

func TestWalletReturnsBalance(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	if _, err := queries.CreateWallet(t.Context(), player.ID); err != nil {
		t.Fatalf("CreateWallet: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodGet, "/api/players/me/wallet", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got struct {
		Balance int64 `json:"balance"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("unmarshalling response: %v", err)
	}
	if got.Balance != 0 {
		t.Errorf("expected balance 0, got %d", got.Balance)
	}
}

func TestVaultCapacityReturnsSlotsUsedAndNextCost(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	if _, err := queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25}); err != nil {
		t.Fatalf("CreateVaultCapacity: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodGet, "/api/players/me/vault-capacity", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got struct {
		Slots        int64 `json:"slots"`
		Used         int64 `json:"used"`
		NextBandCost int64 `json:"nextBandCost"`
		AtMax        bool  `json:"atMax"`
		SlotsPerBand int64 `json:"slotsPerBand"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("unmarshalling response: %v", err)
	}
	if got.Slots != 25 || got.Used != 0 || got.NextBandCost != 50 || got.AtMax || got.SlotsPerBand != 5 {
		t.Errorf("got %+v, want {Slots:25 Used:0 NextBandCost:50 AtMax:false SlotsPerBand:5}", got)
	}
}

func TestPurchaseSlotsDebitsWalletAndIncreasesCapacity(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	if _, err := queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25}); err != nil {
		t.Fatalf("CreateVaultCapacity: %v", err)
	}
	wallet, err := queries.CreateWallet(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("CreateWallet: %v", err)
	}
	if _, err := queries.DebitWallet(t.Context(), db.DebitWalletParams{Amount: -100, PlayerID: wallet.PlayerID}); err != nil { // credit 100 by debiting -100
		t.Fatalf("seeding balance: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodPost, "/api/players/me/vault-capacity/purchase", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	var got struct {
		Slots   int64 `json:"slots"`
		Used    int64 `json:"used"`
		Balance int64 `json:"balance"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("unmarshalling response: %v", err)
	}
	if got.Slots != 30 {
		t.Errorf("expected 30 slots after one purchase, got %d", got.Slots)
	}
	if got.Balance != 50 { // 100 - band-1 cost (50)
		t.Errorf("expected balance 50 after purchase, got %d", got.Balance)
	}

	cap, err := queries.GetVaultCapacityByPlayerID(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("GetVaultCapacityByPlayerID: %v", err)
	}
	if cap.Slots != 30 {
		t.Errorf("persisted slots = %d, want 30", cap.Slots)
	}
}

func TestPurchaseSlotsRejectsInsufficientBalance(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	if _, err := queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 25}); err != nil {
		t.Fatalf("CreateVaultCapacity: %v", err)
	}
	if _, err := queries.CreateWallet(t.Context(), player.ID); err != nil {
		t.Fatalf("CreateWallet: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodPost, "/api/players/me/vault-capacity/purchase", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400, got %d: %s", rec.Code, rec.Body.String())
	}
	if !strings.Contains(rec.Body.String(), "insufficient balance") {
		t.Errorf("expected rejection message about insufficient balance, got %q", rec.Body.String())
	}

	cap, err := queries.GetVaultCapacityByPlayerID(t.Context(), player.ID)
	if err != nil {
		t.Fatalf("GetVaultCapacityByPlayerID: %v", err)
	}
	if cap.Slots != 25 {
		t.Errorf("expected slots unchanged at 25 after rejected purchase, got %d", cap.Slots)
	}
}

func TestPurchaseSlotsRejectsAtMax(t *testing.T) {
	router, sessions, queries, _ := newTestRouter(t)
	player, err := queries.CreatePlayer(t.Context(), db.CreatePlayerParams{ID: "player-1", DiscordID: "discord-1", Username: "tester"})
	if err != nil {
		t.Fatalf("CreatePlayer: %v", err)
	}
	if _, err := queries.CreateVaultCapacity(t.Context(), db.CreateVaultCapacityParams{PlayerID: player.ID, Slots: 1000}); err != nil {
		t.Fatalf("CreateVaultCapacity: %v", err)
	}
	if _, err := queries.CreateWallet(t.Context(), player.ID); err != nil {
		t.Fatalf("CreateWallet: %v", err)
	}
	cookie := seedSession(t, sessions, player.ID)

	req := httptest.NewRequest(http.MethodPost, "/api/players/me/vault-capacity/purchase", nil)
	req.AddCookie(cookie)
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)

	if rec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400, got %d: %s", rec.Code, rec.Body.String())
	}
	if !strings.Contains(rec.Body.String(), "maximum") {
		t.Errorf("expected rejection message about maximum, got %q", rec.Body.String())
	}
}
