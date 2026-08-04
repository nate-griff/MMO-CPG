package api

import (
	"database/sql"
	"encoding/json"
	"net/http"
	"time"

	"github.com/alexedwards/scs/v2"
	"github.com/google/uuid"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// AdapterLinkHandler implements the device-code linking flow the Minecraft
// mod uses to obtain an adapter token without a browser embed: Start (mod
// requests a code, unauthenticated), Confirm (player enters the code on the
// dashboard, session-authenticated), Poll (mod polls for claim status,
// unauthenticated — issues the adapter token on the first poll after
// confirm).
type AdapterLinkHandler struct {
	Sessions *scs.SessionManager
	Queries  *db.Queries
	DB       *sql.DB
}

func generateLinkCode() string {
	// 8 hex chars from a UUID's first bytes — enough entropy for a
	// 10-minute-TTL, single-use, self-hosted-scale code.
	return uuid.NewString()[:8]
}

func (h *AdapterLinkHandler) Start(w http.ResponseWriter, r *http.Request) {
	link, err := h.Queries.CreateDeviceLink(r.Context(), db.CreateDeviceLinkParams{
		Code: generateLinkCode(),
		// UTC, not local time: ConfirmDeviceLink's WHERE clause compares
		// expires_at against SQLite's CURRENT_TIMESTAMP, which is always
		// UTC. A local timestamp on a host west of UTC (e.g. EDT, UTC-4)
		// would already appear "expired" relative to CURRENT_TIMESTAMP.
		ExpiresAt: time.Now().UTC().Add(10 * time.Minute),
	})
	if err != nil {
		http.Error(w, "failed to create device link", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]string{"code": link.Code, "expiresAt": link.ExpiresAt.Format(time.RFC3339)})
}

func (h *AdapterLinkHandler) Confirm(w http.ResponseWriter, r *http.Request) {
	playerID := h.Sessions.GetString(r.Context(), auth.SessionKeyPlayerID)
	var req struct {
		Code string `json:"code"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Code == "" {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	if _, err := h.Queries.ConfirmDeviceLink(r.Context(), db.ConfirmDeviceLinkParams{
		PlayerID: sql.NullString{String: playerID, Valid: true},
		Code:     req.Code,
	}); err != nil {
		http.Error(w, "invalid or expired code", http.StatusBadRequest)
		return
	}
	w.WriteHeader(http.StatusOK)
}

func (h *AdapterLinkHandler) Poll(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	code := r.URL.Query().Get("code")
	link, err := h.Queries.GetDeviceLinkByCode(ctx, code)
	if err != nil {
		http.Error(w, "unknown code", http.StatusNotFound)
		return
	}

	switch {
	// No code path ever writes status = 'Expired' (no reaper job exists in
	// this plan), so an unconfirmed code past its expires_at would stay
	// "Pending" forever and poll as 202 indefinitely without this check.
	case link.Status == "Pending" && time.Now().UTC().After(link.ExpiresAt):
		http.Error(w, "code already used or expired", http.StatusGone)
	case link.Status == "Pending":
		// Content-Type must be set before WriteHeader — once the status
		// line is written, header mutations from writeJSON's own
		// w.Header().Set call would be silently dropped on the wire.
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusAccepted)
		writeJSON(w, map[string]string{"status": "pending"})
	case link.Status == "Confirmed":
		raw, hash, err := auth.GenerateAdapterToken()
		if err != nil {
			http.Error(w, "failed to issue token", http.StatusInternalServerError)
			return
		}

		tx, err := h.DB.BeginTx(ctx, nil)
		if err != nil {
			http.Error(w, "failed to start transaction", http.StatusInternalServerError)
			return
		}
		defer tx.Rollback()
		txQueries := h.Queries.WithTx(tx)

		if _, err := txQueries.CreateAdapterToken(ctx, db.CreateAdapterTokenParams{
			TokenHash: hash, PlayerID: link.PlayerID.String, Label: "Minecraft mod",
		}); err != nil {
			http.Error(w, "failed to issue token", http.StatusInternalServerError)
			return
		}
		if _, err := txQueries.ClaimDeviceLink(ctx, code); err != nil {
			http.Error(w, "failed to claim link", http.StatusInternalServerError)
			return
		}
		if err := tx.Commit(); err != nil {
			http.Error(w, "failed to commit claim", http.StatusInternalServerError)
			return
		}

		writeJSON(w, map[string]string{"token": raw, "playerId": link.PlayerID.String})
	default: // Claimed or Expired
		http.Error(w, "code already used or expired", http.StatusGone)
	}
}
