package api

import (
	"net/http"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
)

// allowGame reports whether the caller may act on gameID, and answers 403 if
// not. The dashboard may act on any game. A client or server may act only on
// the game it is linked to, and one with no game may act on none.
//
// Every route that names a game, in its path, query or body, or through a
// session, has to call this. Reads of the whole vault do not.
func allowGame(w http.ResponseWriter, c auth.Caller, gameID string) bool {
	if c.Kind == auth.CallerDashboard || (c.GameID != "" && c.GameID == gameID) {
		return true
	}
	http.Error(w, "this link is for another game", http.StatusForbidden)
	return false
}
