package auth

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"log"
	"net/http"
	"strings"

	"github.com/alexedwards/scs/v2"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// GenerateAdapterToken returns a new 256-bit random token in both its raw
// form (sent to the client once, never stored) and its SHA-256 hash (what
// actually gets persisted to adapter_tokens.token_hash).
func GenerateAdapterToken() (raw string, hash string, err error) {
	buf := make([]byte, 32)
	if _, err := rand.Read(buf); err != nil {
		return "", "", err
	}
	raw = hex.EncodeToString(buf)
	return raw, HashAdapterToken(raw), nil
}

func HashAdapterToken(raw string) string {
	sum := sha256.Sum256([]byte(raw))
	return hex.EncodeToString(sum[:])
}

// RequireAdapterTokenOrSession accepts an existing cookie session (dashboard),
// an `Authorization: Bearer <token>` adapter token (mod), or a game server
// acting for a player who approved it (see servercred.go), so all of them can
// share the same /api routes. On a valid Authorization header it
// resolves the caller into the request context (see CallerFrom)
// rather than the session store -- the mod never sends or stores cookies, so
// writing to the session on every bearer-authenticated request would mint a
// brand-new, never-reclaimed session row per request instead of reusing
// anything. Downstream handlers call CallerFrom or PlayerID to stay
// agnostic to which auth path succeeded.
func RequireAdapterTokenOrSession(sessions *scs.SessionManager, queries *db.Queries) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if sessions.GetString(r.Context(), SessionKeyPlayerID) != "" {
				next.ServeHTTP(w, r)
				return
			}

			if secret, ok := serverSecret(r); ok {
				caller, ok := requireServerCaller(w, r, queries, secret)
				if !ok {
					return
				}
				next.ServeHTTP(w, r.WithContext(context.WithValue(r.Context(), callerContextKey, caller)))
				return
			}

			authHeader := r.Header.Get("Authorization")
			raw, ok := strings.CutPrefix(authHeader, "Bearer ")
			if !ok || raw == "" {
				http.Error(w, "unauthorized", http.StatusUnauthorized)
				return
			}

			token, err := queries.GetAdapterTokenByHash(r.Context(), HashAdapterToken(raw))
			if errors.Is(err, sql.ErrNoRows) {
				http.Error(w, "unauthorized", http.StatusUnauthorized)
				return
			}
			// Not a 401: the mod drops its link when the vault rejects its
			// token, and a database fault says nothing about the token.
			if err != nil {
				log.Printf("look up adapter token: %v", err)
				http.Error(w, "failed to check token", http.StatusInternalServerError)
				return
			}

			// A failed "touch" of last_used_at is a non-fatal bookkeeping
			// miss, not an auth failure — the token itself is already
			// verified valid above, so don't reject the request over it.
			// Still surface it via the standard logger rather than
			// discarding it silently.
			if err := queries.TouchAdapterToken(r.Context(), token.TokenHash); err != nil {
				log.Printf("touch adapter token %s: %v", token.TokenHash, err)
			}
			// Carry the resolved caller for the duration of this
			// request via the request context only, never the session
			// store or cookie (see CallerFrom's doc comment for why).
			// Unlike sessions.Put, which mutates data already reachable
			// through the existing context, context.WithValue returns a
			// new context that has to be threaded through explicitly by
			// replacing r itself.
			ctx := context.WithValue(r.Context(), callerContextKey, Caller{
				PlayerID: token.PlayerID, Kind: CallerClient, GameID: token.GameID,
			})
			next.ServeHTTP(w, r.WithContext(ctx))
		})
	}
}
