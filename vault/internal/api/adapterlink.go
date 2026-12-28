package api

import (
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"time"

	"github.com/alexedwards/scs/v2"
	"github.com/go-chi/chi/v5"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// AdapterLinkHandler implements the device-code linking flow the Minecraft
// mod uses to obtain an adapter token without a browser embed: Start (mod
// requests a code, unauthenticated), Confirm (player enters the code on the
// dashboard, session-authenticated), Poll (mod polls for claim status,
// unauthenticated — issues the adapter token on the first poll after
// confirm). Preview, Confirm and Revoke also cover game servers' links, whose
// own side is in serverlink.go.
type AdapterLinkHandler struct {
	Sessions *scs.SessionManager
	Queries  *db.Queries
	DB       *sql.DB
}

func generateLinkCode() (string, error) {
	// 8 random bytes hex-encoded to 16 chars = a true 64 bits, same
	// crypto/rand + hex.EncodeToString shape as auth.GenerateAdapterToken
	// (just fewer bytes). An earlier version of this fix sliced a v4
	// UUID's dash-stripped string instead, reasoning that a fixed cut
	// position would avoid the UUID's fixed version/variant nibbles --
	// wrong: index 12 of that stripped string is the version nibble
	// (always '4'), so the slice landed on it, and review caught that the
	// claimed 64 bits was actually 60. Generating the exact byte count
	// needed sidesteps reasoning about a UUID's internal layout entirely.
	//
	// This code is both the string a human types into the dashboard and
	// the bearer value Poll accepts unauthenticated, so it carries more
	// weight than an ordinary display id: the original 8 hex chars (32
	// bits, before this hardening pass) made a determined brute-force
	// attempt merely impractical rather than infeasible. 64 bits is still
	// short enough to read off a screen and type by hand -- this
	// intentionally widens the single-code design (see Poll's Confirmed
	// branch for the other half of this hardening pass) rather than
	// splitting into a separate short user code and long device secret,
	// which would need coordinated changes across the mod, the dashboard,
	// and this handler for a tool that is localhost-only in Phase 1.
	buf := make([]byte, 8)
	if _, err := rand.Read(buf); err != nil {
		return "", err
	}
	return hex.EncodeToString(buf), nil
}

// defaultLinkGame is the game a link is for when the adapter names none.
// Minecraft was the only adapter before links had a game, and its mod sends no
// body.
const defaultLinkGame = "minecraft"

// maxGameIDLength bounds what this unauthenticated route will store.
const maxGameIDLength = 64

func (h *AdapterLinkHandler) Start(w http.ResponseWriter, r *http.Request) {
	var req struct {
		GameID string `json:"gameId"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil && !errors.Is(err, io.EOF) {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	if len(req.GameID) > maxGameIDLength {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	if req.GameID == "" {
		req.GameID = defaultLinkGame
	}
	code, err := generateLinkCode()
	if err != nil {
		http.Error(w, "failed to create device link", http.StatusInternalServerError)
		return
	}
	link, err := h.Queries.CreateDeviceLink(r.Context(), db.CreateDeviceLinkParams{
		Code: code,
		// UTC, not local time: ConfirmDeviceLink's WHERE clause compares
		// expires_at against SQLite's CURRENT_TIMESTAMP, which is always
		// UTC. A local timestamp on a host west of UTC (e.g. EDT, UTC-4)
		// would already appear "expired" relative to CURRENT_TIMESTAMP.
		ExpiresAt: time.Now().UTC().Add(10 * time.Minute),
		GameID:    req.GameID,
	})
	if err != nil {
		http.Error(w, "failed to create device link", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]string{"code": link.Code, "expiresAt": link.ExpiresAt.Format(time.RFC3339)})
}

// linkPreviewResponse says what a code would approve. The server fields are set
// only for a game server's code.
type linkPreviewResponse struct {
	Kind        string `json:"kind"`
	GameID      string `json:"gameId"`
	ServerID    string `json:"serverId,omitempty"`
	ServerName  string `json:"serverName,omitempty"`
	SubjectID   string `json:"subjectId,omitempty"`
	SubjectName string `json:"subjectName,omitempty"`
}

// Preview tells the player what a code would approve, and changes nothing.
func (h *AdapterLinkHandler) Preview(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	var req struct {
		Code string `json:"code"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Code == "" {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}

	server, err := h.Queries.GetPendingServerLinkCode(ctx, req.Code)
	if err == nil {
		writeJSON(w, linkPreviewResponse{
			Kind: "server", GameID: server.GameID, ServerID: server.ServerID, ServerName: server.ServerName,
			SubjectID: server.SubjectID, SubjectName: server.SubjectName,
		})
		return
	}
	if !errors.Is(err, sql.ErrNoRows) {
		http.Error(w, "failed to check code", http.StatusInternalServerError)
		return
	}

	link, err := h.Queries.GetDeviceLinkByCode(ctx, req.Code)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		http.Error(w, "failed to check code", http.StatusInternalServerError)
		return
	}
	if err != nil || link.Status != "Pending" || time.Now().UTC().After(link.ExpiresAt) {
		http.Error(w, "invalid or expired code", http.StatusBadRequest)
		return
	}
	writeJSON(w, linkPreviewResponse{Kind: "client", GameID: link.GameID})
}

// Confirm approves a code of either kind for the signed-in player. A game
// server's code must come with the server and game account that Preview showed,
// so that nobody approves a server without having seen which one it is.
func (h *AdapterLinkHandler) Confirm(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	playerID := auth.PlayerID(r, h.Sessions)
	var req struct {
		Code      string `json:"code"`
		ServerID  string `json:"serverId"`
		SubjectID string `json:"subjectId"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Code == "" {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	if req.ServerID != "" || req.SubjectID != "" {
		h.confirmServer(w, r, playerID, req.Code, req.ServerID, req.SubjectID)
		return
	}

	_, err := h.Queries.ConfirmDeviceLink(ctx, db.ConfirmDeviceLinkParams{
		PlayerID: sql.NullString{String: playerID, Valid: true},
		Code:     req.Code,
	})
	if errors.Is(err, sql.ErrNoRows) {
		// Nothing was approved; this read only picks the message.
		if _, err := h.Queries.GetPendingServerLinkCode(ctx, req.Code); err == nil {
			http.Error(w, "this code links a game server: reload this page and enter it again", http.StatusBadRequest)
			return
		}
		http.Error(w, "invalid or expired code", http.StatusBadRequest)
		return
	}
	if err != nil {
		http.Error(w, "failed to link", http.StatusInternalServerError)
		return
	}
	w.WriteHeader(http.StatusOK)
}

// confirmServer uses up a game server's code and stores the approval. A server
// has one vault player per game account and one game account per vault player,
// so this ends any earlier approval of either.
func (h *AdapterLinkHandler) confirmServer(w http.ResponseWriter, r *http.Request, playerID, code, serverID, subjectID string) {
	ctx := r.Context()
	tx, err := h.DB.BeginTx(ctx, nil)
	if err != nil {
		http.Error(w, "failed to start transaction", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)

	link, err := txQueries.ConfirmServerLinkCode(ctx, db.ConfirmServerLinkCodeParams{
		PlayerID: sql.NullString{String: playerID, Valid: true},
		Code:     code, ServerID: serverID, SubjectID: subjectID,
	})
	if errors.Is(err, sql.ErrNoRows) {
		http.Error(w, "invalid or expired code", http.StatusBadRequest)
		return
	}
	if err != nil {
		http.Error(w, "failed to link", http.StatusInternalServerError)
		return
	}
	if _, err := txQueries.RevokeServerGrantForSubject(ctx, db.RevokeServerGrantForSubjectParams{
		ServerID: link.ServerID, SubjectID: link.SubjectID,
	}); err != nil {
		http.Error(w, "failed to link", http.StatusInternalServerError)
		return
	}
	if _, err := txQueries.RevokeServerGrantForPlayer(ctx, db.RevokeServerGrantForPlayerParams{
		ServerID: link.ServerID, PlayerID: playerID,
	}); err != nil {
		http.Error(w, "failed to link", http.StatusInternalServerError)
		return
	}
	if err := txQueries.CreateServerGrant(ctx, db.CreateServerGrantParams{
		ServerID: link.ServerID, PlayerID: playerID, SubjectID: link.SubjectID, SubjectName: link.SubjectName,
	}); err != nil {
		http.Error(w, "failed to link", http.StatusInternalServerError)
		return
	}
	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to link", http.StatusInternalServerError)
		return
	}
	w.WriteHeader(http.StatusOK)
}

type serverGrantResponse struct {
	ServerID    string     `json:"serverId"`
	ServerName  string     `json:"serverName"`
	GameID      string     `json:"gameId"`
	SubjectID   string     `json:"subjectId"`
	SubjectName string     `json:"subjectName"`
	CreatedAt   time.Time  `json:"createdAt"`
	LastUsedAt  *time.Time `json:"lastUsedAt,omitempty"`
}

// Links lists the game servers that may act for this player.
func (h *AdapterLinkHandler) Links(w http.ResponseWriter, r *http.Request) {
	rows, err := h.Queries.ListServerGrantsForPlayer(r.Context(), auth.PlayerID(r, h.Sessions))
	if err != nil {
		http.Error(w, "failed to load links", http.StatusInternalServerError)
		return
	}
	resp := make([]serverGrantResponse, 0, len(rows))
	for _, row := range rows {
		resp = append(resp, serverGrantResponse{
			ServerID: row.ServerID, ServerName: row.ServerName, GameID: row.GameID,
			SubjectID: row.SubjectID, SubjectName: row.SubjectName,
			CreatedAt: row.CreatedAt, LastUsedAt: timePtr(row.LastUsedAt),
		})
	}
	writeJSON(w, resp)
}

// RemoveLink ends this player's approval of one game server.
func (h *AdapterLinkHandler) RemoveLink(w http.ResponseWriter, r *http.Request) {
	revoked, err := h.Queries.RevokeServerGrantForPlayer(r.Context(), db.RevokeServerGrantForPlayerParams{
		ServerID: chi.URLParam(r, "serverId"), PlayerID: auth.PlayerID(r, h.Sessions),
	})
	if err != nil {
		http.Error(w, "failed to unlink", http.StatusInternalServerError)
		return
	}
	if revoked == 0 {
		http.Error(w, "not linked to this server", http.StatusNotFound)
		return
	}
	w.WriteHeader(http.StatusOK)
}

// Revoke unlinks every game and game server this player has linked. A game
// finds out on its next request and offers to link again.
func (h *AdapterLinkHandler) Revoke(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	playerID := auth.PlayerID(r, h.Sessions)

	tx, err := h.DB.BeginTx(ctx, nil)
	if err != nil {
		http.Error(w, "failed to start transaction", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)

	revoked, err := txQueries.RevokeAdapterTokensForPlayer(ctx, playerID)
	if err != nil {
		http.Error(w, "failed to unlink", http.StatusInternalServerError)
		return
	}
	if err := txQueries.ExpireDeviceLinksForPlayer(ctx, sql.NullString{String: playerID, Valid: true}); err != nil {
		http.Error(w, "failed to unlink", http.StatusInternalServerError)
		return
	}
	servers, err := txQueries.RevokeServerGrantsForPlayer(ctx, playerID)
	if err != nil {
		http.Error(w, "failed to unlink", http.StatusInternalServerError)
		return
	}
	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to unlink", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]int64{"revoked": revoked + servers})
}

func (h *AdapterLinkHandler) Poll(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	// code is a bearer-equivalent credential (see generateLinkCode's doc
	// comment above: it's redeemable for a full adapter token in the
	// Confirmed branch below), so it comes from a decoded JSON body, the
	// same shape Confirm already uses -- not r.URL.Query(), where it would
	// land in access logs, proxy logs, and browser history (issue #72 item
	// 3c).
	var req struct {
		Code string `json:"code"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Code == "" {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	code := req.Code
	link, err := h.Queries.GetDeviceLinkByCode(ctx, code)
	if err != nil {
		http.Error(w, "unknown code", http.StatusNotFound)
		return
	}

	switch {
	// The device-link sweeper in internal/reconcile/devicelink.go eventually
	// reaps expired codes, but this check closes the up-to-60s gap before it
	// runs. Without it, an unconfirmed code past its expires_at would poll as
	// 202 indefinitely until the sweeper reaps it.
	case link.Status == "Pending" && time.Now().UTC().After(link.ExpiresAt):
		http.Error(w, "code already used or expired", http.StatusGone)
	case link.Status == "Pending":
		// Content-Type must be set before WriteHeader — once the status
		// line is written, header mutations from writeJSON's own
		// w.Header().Set call would be silently dropped on the wire.
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusAccepted)
		writeJSON(w, map[string]string{"status": "pending"})
	// Same expiry re-check as the Pending case above, to close the gap before
	// the device-link sweeper reaps the expired code. Additionally,
	// ConfirmDeviceLink only enforces expires_at at the
	// moment of confirmation, not afterward, and this handler is the only
	// other place that ever reads it. Without this, a Confirmed code stays
	// a live, unauthenticated, indefinitely-claimable bearer credential for
	// a full adapter token forever -- the real mod's poll loop claims it
	// within 3 seconds of confirmation in the normal flow, so this only
	// matters for a code confirmed but never actually claimed by its own
	// mod (an unusual but real path -- e.g. the player closed the game
	// between confirming on the dashboard and the mod's poll landing), or
	// one an attacker is holding onto rather than racing to claim
	// immediately. link.ExpiresAt is the same 10-minute window set at
	// Start and never extended, so this closes the code's whole lifetime,
	// not just the Pending half of it.
	case link.Status == "Confirmed" && time.Now().UTC().After(link.ExpiresAt):
		http.Error(w, "code already used or expired", http.StatusGone)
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
			TokenHash: hash, PlayerID: link.PlayerID.String, Label: link.GameID + " mod", GameID: link.GameID,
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
