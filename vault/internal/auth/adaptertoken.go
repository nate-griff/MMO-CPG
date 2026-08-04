package auth

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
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

// RequireAdapterTokenOrSession accepts either an existing cookie session
// (dashboard) or an `Authorization: Bearer <token>` adapter token (mod),
// so both callers can share the same /api routes. On a valid bearer token
// it writes the resolved player ID into the session under the same
// SessionKeyPlayerID a cookie session would use, so every downstream
// handler stays agnostic to which auth path succeeded.
func RequireAdapterTokenOrSession(sessions *scs.SessionManager, queries *db.Queries) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if sessions.GetString(r.Context(), SessionKeyPlayerID) != "" {
				next.ServeHTTP(w, r)
				return
			}

			authHeader := r.Header.Get("Authorization")
			raw, ok := strings.CutPrefix(authHeader, "Bearer ")
			if !ok || raw == "" {
				http.Error(w, "unauthorized", http.StatusUnauthorized)
				return
			}

			token, err := queries.GetAdapterTokenByHash(r.Context(), HashAdapterToken(raw))
			if err != nil {
				http.Error(w, "unauthorized", http.StatusUnauthorized)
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
			// Renew the session token before elevating this session to an
			// authenticated identity, mirroring the OAuth callback
			// (discord.go) — this guards against session fixation by
			// ensuring a pre-existing session ID never carries over into a
			// newly-authenticated session.
			if err := sessions.RenewToken(r.Context()); err != nil {
				http.Error(w, "failed to renew session token", http.StatusInternalServerError)
				return
			}
			sessions.Put(r.Context(), SessionKeyPlayerID, token.PlayerID)
			next.ServeHTTP(w, r)
		})
	}
}
