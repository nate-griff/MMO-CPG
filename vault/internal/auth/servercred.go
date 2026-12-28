package auth

import (
	"context"
	"database/sql"
	"errors"
	"log"
	"net/http"
	"strings"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// A game server signs every request with `Authorization: Server <secret>`. To
// act for a player it also names them in VaultPlayerHeader, which works only
// while that player's approval of this server lasts.
const (
	serverAuthPrefix  = "Server "
	VaultPlayerHeader = "X-Vault-Player"
)

// serverSecret returns the secret of a request sent as a game server, and
// whether it was sent as one at all.
func serverSecret(r *http.Request) (string, bool) {
	return strings.CutPrefix(r.Header.Get("Authorization"), serverAuthPrefix)
}

// requireServer looks up the registered server a secret belongs to. If there
// is none it answers the request and returns false.
func requireServer(w http.ResponseWriter, r *http.Request, queries *db.Queries, secret string) (db.GameServer, bool) {
	if secret == "" {
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return db.GameServer{}, false
	}
	server, err := queries.GetGameServerBySecretHash(r.Context(), HashAdapterToken(secret))
	if errors.Is(err, sql.ErrNoRows) {
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return db.GameServer{}, false
	}
	// A database fault says nothing about the secret, so it is not a 401.
	if err != nil {
		log.Printf("look up game server: %v", err)
		http.Error(w, "failed to check server", http.StatusInternalServerError)
		return db.GameServer{}, false
	}
	// Bookkeeping only, as for adapter tokens.
	if err := queries.TouchGameServer(r.Context(), server.ID); err != nil {
		log.Printf("touch game server %s: %v", server.ID, err)
	}
	return server, true
}

// requireServerCaller resolves a game server acting for the player it names.
// Without that player's approval it answers the request and returns false.
func requireServerCaller(w http.ResponseWriter, r *http.Request, queries *db.Queries, secret string) (Caller, bool) {
	server, ok := requireServer(w, r, queries, secret)
	if !ok {
		return Caller{}, false
	}
	playerID := r.Header.Get(VaultPlayerHeader)
	if playerID == "" {
		http.Error(w, "missing "+VaultPlayerHeader+" header", http.StatusForbidden)
		return Caller{}, false
	}
	grant, err := queries.GetServerGrantForPlayer(r.Context(), db.GetServerGrantForPlayerParams{
		ServerID: server.ID, PlayerID: playerID,
	})
	if errors.Is(err, sql.ErrNoRows) {
		http.Error(w, "this player has not approved this server", http.StatusForbidden)
		return Caller{}, false
	}
	if err != nil {
		log.Printf("look up approval of game server %s: %v", server.ID, err)
		http.Error(w, "failed to check approval", http.StatusInternalServerError)
		return Caller{}, false
	}
	if err := queries.TouchServerGrant(r.Context(), db.TouchServerGrantParams{
		ServerID: server.ID, PlayerID: grant.PlayerID,
	}); err != nil {
		log.Printf("touch approval of game server %s: %v", server.ID, err)
	}
	return Caller{
		PlayerID: grant.PlayerID, Kind: CallerServer, GameID: server.GameID, ServerID: server.ID,
	}, true
}

// RequireServer lets through only a registered game server, for the routes a
// server calls as itself rather than for a player. It never looks at a cookie
// session or an adapter token.
func RequireServer(queries *db.Queries) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			// Anything but a server header leaves no secret to look up.
			secret, sent := serverSecret(r)
			if !sent {
				secret = ""
			}
			server, ok := requireServer(w, r, queries, secret)
			if !ok {
				return
			}
			next.ServeHTTP(w, r.WithContext(context.WithValue(r.Context(), serverIDContextKey, server.ID)))
		})
	}
}

// ServerID returns the id of the game server RequireServer let through, or ""
// on any other route.
func ServerID(r *http.Request) string {
	id, _ := r.Context().Value(serverIDContextKey).(string)
	return id
}
