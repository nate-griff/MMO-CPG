package api

import (
	"log"
	"net/http"
	"strings"

	"github.com/go-chi/chi/v5"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// refusedMod is a mod an adapter turns itself off beside, unless an
// administrator of this vault has unblocked it.
type refusedMod struct {
	ID     string
	Name   string
	Reason string
}

// refusedMods lists them by game. The Stardew adapter ships the same ids in
// Core/MidDaySaveMods.cs, and its contract tests fail when the two differ.
var refusedMods = map[string][]refusedMod{
	"stardew": {
		{"DLX.QuickSave", "Quick Save", "A key press saves the farm during the day, and another loads that save."},
		{"tbonehunter.QuickSaveAutomated", "QuickSave Automated", "Makes Quick Save save on a timer."},
		{"NoobSama101.MultiSaveCheckpoint", "Multi Save Checkpoint", "A key press runs the game's own save during the day."},
		{"NoobSama101.MultiSaveCheckpointQuickSaveEdition", "Multi Save Checkpoint, QuickSave Edition",
			"Needs Quick Save, so it is taken to save during the day the same way."},
		{"Omegasis.SaveAnywhere", "Save Anywhere (and Redux)", "Saves almost any time, without sleeping."},
	},
}

type modSettingResponse struct {
	ID      string `json:"id"`
	Name    string `json:"name,omitempty"`
	Reason  string `json:"reason,omitempty"`
	Blocked bool   `json:"blocked"`
}

// modSettings is a game's refused mods, each with whether it is blocked now.
func modSettings(r *http.Request, queries *db.Queries, gameID string) ([]modSettingResponse, error) {
	unblocked, err := queries.ListUnblockedMods(r.Context(), gameID)
	if err != nil {
		return nil, err
	}
	allowed := make(map[string]bool, len(unblocked))
	for _, id := range unblocked {
		allowed[id] = true
	}
	resp := make([]modSettingResponse, 0, len(refusedMods[gameID]))
	for _, mod := range refusedMods[gameID] {
		resp = append(resp, modSettingResponse{ID: mod.ID, Name: mod.Name, Reason: mod.Reason, Blocked: !allowed[mod.ID]})
	}
	return resp, nil
}

// ModsHandler tells an adapter which listed mods are blocked. It is public: the
// mod asks before the player has linked, and the answer names no player.
type ModsHandler struct {
	Queries *db.Queries
}

func (h *ModsHandler) List(w http.ResponseWriter, r *http.Request) {
	mods, err := modSettings(r, h.Queries, chi.URLParam(r, "gameId"))
	if err != nil {
		http.Error(w, "failed to load mods", http.StatusInternalServerError)
		return
	}
	// The adapter needs no more than this.
	for i := range mods {
		mods[i].Name, mods[i].Reason = "", ""
	}
	writeJSON(w, mods)
}

// AdminModsHandler blocks and unblocks listed mods. It must only be mounted on
// the admin router.
type AdminModsHandler struct {
	Queries *db.Queries
}

func (h *AdminModsHandler) List(w http.ResponseWriter, r *http.Request) {
	mods, err := modSettings(r, h.Queries, chi.URLParam(r, "gameId"))
	if err != nil {
		http.Error(w, "failed to load mods", http.StatusInternalServerError)
		return
	}
	writeJSON(w, mods)
}

func (h *AdminModsHandler) Unblock(w http.ResponseWriter, r *http.Request) {
	h.set(w, r, false)
}

func (h *AdminModsHandler) Block(w http.ResponseWriter, r *http.Request) {
	h.set(w, r, true)
}

func (h *AdminModsHandler) set(w http.ResponseWriter, r *http.Request, blocked bool) {
	gameID := chi.URLParam(r, "gameId")
	// Mod ids ignore case, so the listed spelling is the one stored.
	var id string
	for _, mod := range refusedMods[gameID] {
		if strings.EqualFold(mod.ID, chi.URLParam(r, "modId")) {
			id = mod.ID
		}
	}
	if id == "" {
		http.Error(w, "that mod is not on the list", http.StatusNotFound)
		return
	}
	var err error
	verb := "unblocked"
	if blocked {
		verb = "blocked"
		err = h.Queries.BlockMod(r.Context(), db.BlockModParams{GameID: gameID, ModID: id})
	} else {
		err = h.Queries.UnblockMod(r.Context(), db.UnblockModParams{GameID: gameID, ModID: id})
	}
	if err != nil {
		http.Error(w, "failed to change the mod", http.StatusInternalServerError)
		return
	}
	log.Printf("admin %s %s mod %s", verb, gameID, id)
	w.WriteHeader(http.StatusOK)
}
