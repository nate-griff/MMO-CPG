package api

import (
	"encoding/json"
	"net/http"

	"github.com/alexedwards/scs/v2"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
	"github.com/nate-griff/MMO-CPG/vault/internal/db"
	"github.com/nate-griff/MMO-CPG/vault/internal/models"
)

type PlayersHandler struct {
	Sessions *scs.SessionManager
	Queries  *db.Queries
}

func (h *PlayersHandler) Me(w http.ResponseWriter, r *http.Request) {
	playerID := h.Sessions.GetString(r.Context(), auth.SessionKeyPlayerID)
	row, err := h.Queries.GetPlayerByID(r.Context(), playerID)
	if err != nil {
		http.Error(w, "player not found", http.StatusInternalServerError)
		return
	}
	writeJSON(w, models.PlayerFromDB(row))
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	json.NewEncoder(w).Encode(v)
}
