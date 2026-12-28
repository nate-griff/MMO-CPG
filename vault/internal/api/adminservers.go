package api

import (
	"database/sql"
	"encoding/json"
	"log"
	"net/http"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/go-chi/chi/v5"
	"github.com/google/uuid"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// AdminServersHandler registers the game servers that may act for players who
// approve them. It must only be mounted on the admin router: players trust a
// server by the name an administrator gave it.
type AdminServersHandler struct {
	Queries *db.Queries
	DB      *sql.DB
}

// maxDisplayNameLength bounds a name shown to a player who is deciding
// whether to approve a server: the server's own, or their account in its game.
const maxDisplayNameLength = 64

// validDisplayName refuses characters that do not print, which could make a
// name read as something else on the approval page.
func validDisplayName(name string) bool {
	if strings.TrimSpace(name) == "" || !utf8.ValidString(name) || utf8.RuneCountInString(name) > maxDisplayNameLength {
		return false
	}
	for _, c := range name {
		if !unicode.IsPrint(c) {
			return false
		}
	}
	return true
}

type gameServerResponse struct {
	ID         string     `json:"id"`
	Name       string     `json:"name"`
	GameID     string     `json:"gameId"`
	CreatedAt  time.Time  `json:"createdAt"`
	LastUsedAt *time.Time `json:"lastUsedAt,omitempty"`
	RevokedAt  *time.Time `json:"revokedAt,omitempty"`
}

func timePtr(t sql.NullTime) *time.Time {
	if !t.Valid {
		return nil
	}
	return &t.Time
}

// List returns every server, revoked ones too, because items keep naming the
// server that vouched for them.
func (h *AdminServersHandler) List(w http.ResponseWriter, r *http.Request) {
	rows, err := h.Queries.ListGameServers(r.Context())
	if err != nil {
		http.Error(w, "failed to load servers", http.StatusInternalServerError)
		return
	}
	resp := make([]gameServerResponse, 0, len(rows))
	for _, row := range rows {
		resp = append(resp, gameServerResponse{
			ID: row.ID, Name: row.Name, GameID: row.GameID, CreatedAt: row.CreatedAt,
			LastUsedAt: timePtr(row.LastUsedAt), RevokedAt: timePtr(row.RevokedAt),
		})
	}
	writeJSON(w, resp)
}

// writeServerSecret sends a new secret. This is the only time it is ever sent,
// since the vault keeps just its hash.
func writeServerSecret(w http.ResponseWriter, id, secret string) {
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, map[string]string{"id": id, "secret": secret})
}

func (h *AdminServersHandler) Create(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Name   string `json:"name"`
		GameID string `json:"gameId"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	req.Name, req.GameID = strings.TrimSpace(req.Name), strings.TrimSpace(req.GameID)
	if !validDisplayName(req.Name) {
		http.Error(w, "a server needs a name of at most 64 printable characters", http.StatusBadRequest)
		return
	}
	if req.GameID == "" || len(req.GameID) > maxGameIDLength {
		http.Error(w, "a server needs a game id of at most 64 characters", http.StatusBadRequest)
		return
	}
	secret, hash, err := auth.GenerateAdapterToken()
	if err != nil {
		http.Error(w, "failed to create secret", http.StatusInternalServerError)
		return
	}
	server, err := h.Queries.CreateGameServer(r.Context(), db.CreateGameServerParams{
		ID: uuid.NewString(), Name: req.Name, GameID: req.GameID, SecretHash: hash,
	})
	if err != nil {
		http.Error(w, "failed to add server", http.StatusInternalServerError)
		return
	}
	log.Printf("admin added game server %s", server.ID)
	writeServerSecret(w, server.ID, secret)
}

// Rotate replaces a server's secret. The old one stops working at once, and
// the players who approved the server need not approve it again.
func (h *AdminServersHandler) Rotate(w http.ResponseWriter, r *http.Request) {
	id := chi.URLParam(r, "id")
	secret, hash, err := auth.GenerateAdapterToken()
	if err != nil {
		http.Error(w, "failed to create secret", http.StatusInternalServerError)
		return
	}
	changed, err := h.Queries.RotateGameServerSecret(r.Context(), db.RotateGameServerSecretParams{SecretHash: hash, ID: id})
	if err != nil {
		http.Error(w, "failed to change secret", http.StatusInternalServerError)
		return
	}
	if changed == 0 {
		http.Error(w, "server not found or revoked", http.StatusNotFound)
		return
	}
	log.Printf("admin changed the secret of game server %s", id)
	writeServerSecret(w, id, secret)
}

// Revoke ends a server and every approval of it, for good.
func (h *AdminServersHandler) Revoke(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	id := chi.URLParam(r, "id")
	tx, err := h.DB.BeginTx(ctx, nil)
	if err != nil {
		http.Error(w, "failed to start transaction", http.StatusInternalServerError)
		return
	}
	defer tx.Rollback()
	txQueries := h.Queries.WithTx(tx)

	changed, err := txQueries.RevokeGameServer(ctx, id)
	if err != nil {
		http.Error(w, "failed to revoke server", http.StatusInternalServerError)
		return
	}
	if changed == 0 {
		http.Error(w, "server not found or revoked", http.StatusNotFound)
		return
	}
	if err := txQueries.RevokeServerGrantsForServer(ctx, id); err != nil {
		http.Error(w, "failed to revoke server", http.StatusInternalServerError)
		return
	}
	if err := tx.Commit(); err != nil {
		http.Error(w, "failed to revoke server", http.StatusInternalServerError)
		return
	}
	log.Printf("admin revoked game server %s", id)
	w.WriteHeader(http.StatusOK)
}
