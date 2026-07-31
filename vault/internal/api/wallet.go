package api

import (
	"database/sql"
	"net/http"

	"github.com/alexedwards/scs/v2"
	"github.com/google/uuid"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/economy"
)

type WalletHandler struct {
	Sessions *scs.SessionManager
	Queries  *db.Queries
	DB       *sql.DB
}

type walletResponse struct {
	Balance int64 `json:"balance"`
}

type vaultCapacityResponse struct {
	Slots        int64 `json:"slots"`
	Used         int64 `json:"used"`
	NextBandCost int64 `json:"nextBandCost"`
	AtMax        bool  `json:"atMax"`
	SlotsPerBand int64 `json:"slotsPerBand"`
}

type purchaseResponse struct {
	Slots   int64 `json:"slots"`
	Used    int64 `json:"used"`
	Balance int64 `json:"balance"`
}

func (h *WalletHandler) Wallet(w http.ResponseWriter, r *http.Request) {
	playerID := h.Sessions.GetString(r.Context(), auth.SessionKeyPlayerID)
	wallet, err := h.Queries.GetWalletByPlayerID(r.Context(), playerID)
	if err != nil {
		http.Error(w, "failed to load wallet", http.StatusInternalServerError)
		return
	}
	writeJSON(w, walletResponse{Balance: wallet.Balance})
}

func (h *WalletHandler) VaultCapacity(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	playerID := h.Sessions.GetString(ctx, auth.SessionKeyPlayerID)

	cap, err := h.Queries.GetVaultCapacityByPlayerID(ctx, playerID)
	if err != nil {
		http.Error(w, "failed to load vault capacity", http.StatusInternalServerError)
		return
	}
	used, err := h.Queries.CountStoredItemsByOwner(ctx, playerID)
	if err != nil {
		http.Error(w, "failed to count stored items", http.StatusInternalServerError)
		return
	}
	cfg, err := h.Queries.GetEconomyConfig(ctx)
	if err != nil {
		http.Error(w, "failed to load economy config", http.StatusInternalServerError)
		return
	}
	_, nextCost, atMax := economy.NextBandCost(cfg, cap.Slots)
	writeJSON(w, vaultCapacityResponse{Slots: cap.Slots, Used: used, NextBandCost: nextCost, AtMax: atMax, SlotsPerBand: cfg.SlotsPerBand})
}

func (h *WalletHandler) PurchaseSlots(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	playerID := h.Sessions.GetString(ctx, auth.SessionKeyPlayerID)

	tx, err := h.DB.BeginTx(ctx, nil)
	if err != nil {
		http.Error(w, "failed to start transaction", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)

	cfg, err := txQueries.GetEconomyConfig(ctx)
	if err != nil {
		http.Error(w, "failed to load economy config", http.StatusInternalServerError)
		return
	}
	cap, err := txQueries.GetVaultCapacityByPlayerID(ctx, playerID)
	if err != nil {
		http.Error(w, "failed to load vault capacity", http.StatusInternalServerError)
		return
	}
	_, cost, atMax := economy.NextBandCost(cfg, cap.Slots)
	if atMax {
		http.Error(w, "vault capacity already at maximum", http.StatusBadRequest)
		return
	}
	wallet, err := txQueries.GetWalletByPlayerID(ctx, playerID)
	if err != nil {
		http.Error(w, "failed to load wallet", http.StatusInternalServerError)
		return
	}
	if wallet.Balance < cost {
		http.Error(w, "insufficient balance", http.StatusBadRequest)
		return
	}

	newWallet, err := txQueries.DebitWallet(ctx, db.DebitWalletParams{Amount: cost, PlayerID: playerID})
	if err != nil {
		http.Error(w, "failed to debit wallet", http.StatusInternalServerError)
		return
	}
	if _, err := txQueries.CreateWalletTransaction(ctx, db.CreateWalletTransactionParams{
		ID:           uuid.NewString(),
		PlayerID:     playerID,
		Amount:       -cost,
		BalanceAfter: newWallet.Balance,
		Reason:       "slot_purchase",
	}); err != nil {
		http.Error(w, "failed to record wallet transaction", http.StatusInternalServerError)
		return
	}
	newCap, err := txQueries.IncrementVaultCapacitySlots(ctx, db.IncrementVaultCapacitySlotsParams{Delta: cfg.SlotsPerBand, PlayerID: playerID})
	if err != nil {
		http.Error(w, "failed to increase vault capacity", http.StatusInternalServerError)
		return
	}
	used, err := txQueries.CountStoredItemsByOwner(ctx, playerID)
	if err != nil {
		http.Error(w, "failed to count stored items", http.StatusInternalServerError)
		return
	}
	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to commit purchase", http.StatusInternalServerError)
		return
	}

	writeJSON(w, purchaseResponse{Slots: newCap.Slots, Used: used, Balance: newWallet.Balance})
}
