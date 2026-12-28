package api

import (
	"database/sql"
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"regexp"
	"time"

	"github.com/go-chi/chi/v5"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// serverLinkTTL is how long a player has to approve a server's code.
const serverLinkTTL = 10 * time.Minute

// validSubjectID matches a player's id in a game, such as a Minecraft UUID. It
// travels in URLs, so it is kept to characters that need no escaping there.
var validSubjectID = regexp.MustCompile(`^[A-Za-z0-9_-]{1,64}$`)

// ServerLinkHandler links a player to a game server. The server asks for a
// code (Start) and shows it to the player, who approves it on the dashboard
// (AdapterLinkHandler's Preview and Confirm). The server then learns which
// vault player that is (Poll). No token changes hands: the server keeps using
// its own secret, and the approval is what lets it name that player.
//
// Every route here sits behind auth.RequireServer.
type ServerLinkHandler struct {
	Queries *db.Queries
	// StartLimiter is keyed on the server and the game account together, so
	// one player pressing Link over and over holds up nobody else.
	StartLimiter *ipRateLimiter
}

func (h *ServerLinkHandler) Start(w http.ResponseWriter, r *http.Request) {
	serverID := auth.ServerID(r)
	var req struct {
		SubjectID   string `json:"subjectId"`
		SubjectName string `json:"subjectName"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil ||
		!validSubjectID.MatchString(req.SubjectID) || !validDisplayName(req.SubjectName) {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	if !h.StartLimiter.getLimiter(serverID + " " + req.SubjectID).Allow() {
		http.Error(w, "too many requests", http.StatusTooManyRequests)
		return
	}
	code, err := generateLinkCode()
	if err != nil {
		http.Error(w, "failed to create link code", http.StatusInternalServerError)
		return
	}
	link, err := h.Queries.CreateServerLinkCode(r.Context(), db.CreateServerLinkCodeParams{
		Code: code, ServerID: serverID, SubjectID: req.SubjectID, SubjectName: req.SubjectName,
		// UTC, as for device links: SQLite compares it with CURRENT_TIMESTAMP.
		ExpiresAt: time.Now().UTC().Add(serverLinkTTL),
	})
	if err != nil {
		log.Printf("create link code for game server %s: %v", serverID, err)
		http.Error(w, "failed to create link code", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]string{"code": link.Code, "expiresAt": link.ExpiresAt.Format(time.RFC3339)})
}

// Poll answers 202 until the player approves, then gives the player's id once.
// A server that misses that answer can ask Player instead.
func (h *ServerLinkHandler) Poll(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	serverID := auth.ServerID(r)
	var req struct {
		Code string `json:"code"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Code == "" {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	link, err := h.Queries.GetServerLinkCode(ctx, db.GetServerLinkCodeParams{Code: req.Code, ServerID: serverID})
	if errors.Is(err, sql.ErrNoRows) {
		http.Error(w, "unknown code", http.StatusNotFound)
		return
	}
	if err != nil {
		http.Error(w, "failed to check code", http.StatusInternalServerError)
		return
	}

	expired := time.Now().UTC().After(link.ExpiresAt)
	if link.Status == "Pending" && !expired {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusAccepted)
		writeJSON(w, map[string]string{"status": "pending"})
		return
	}
	if link.Status != "Confirmed" || expired {
		http.Error(w, "code already used or expired", http.StatusGone)
		return
	}
	// The player may have unlinked, or another account may have taken over,
	// since the code was approved.
	grant, err := h.Queries.GetServerGrantForSubject(ctx, db.GetServerGrantForSubjectParams{
		ServerID: serverID, SubjectID: link.SubjectID,
	})
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		http.Error(w, "failed to check approval", http.StatusInternalServerError)
		return
	}
	if err != nil || grant.PlayerID != link.PlayerID.String {
		http.Error(w, "code already used or expired", http.StatusGone)
		return
	}
	claimed, err := h.Queries.ClaimServerLinkCode(ctx, link.Code)
	if err != nil {
		http.Error(w, "failed to use code", http.StatusInternalServerError)
		return
	}
	if claimed == 0 {
		http.Error(w, "code already used or expired", http.StatusGone)
		return
	}
	writeJSON(w, map[string]string{"playerId": grant.PlayerID})
}

// Player says which vault player a game account is linked to on this server.
func (h *ServerLinkHandler) Player(w http.ResponseWriter, r *http.Request) {
	grant, err := h.Queries.GetServerGrantForSubject(r.Context(), db.GetServerGrantForSubjectParams{
		ServerID: auth.ServerID(r), SubjectID: chi.URLParam(r, "subjectId"),
	})
	if errors.Is(err, sql.ErrNoRows) {
		http.Error(w, "not linked", http.StatusNotFound)
		return
	}
	if err != nil {
		http.Error(w, "failed to load link", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]string{"playerId": grant.PlayerID, "username": grant.Username})
}

// Unlink ends a game account's link at its player's request in the game. It
// succeeds when there is nothing to end, so that it can be sent again.
func (h *ServerLinkHandler) Unlink(w http.ResponseWriter, r *http.Request) {
	revoked, err := h.Queries.RevokeServerGrantForSubject(r.Context(), db.RevokeServerGrantForSubjectParams{
		ServerID: auth.ServerID(r), SubjectID: chi.URLParam(r, "subjectId"),
	})
	if err != nil {
		http.Error(w, "failed to unlink", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]int64{"revoked": revoked})
}
