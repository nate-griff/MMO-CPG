package api

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"regexp"

	"github.com/nate-griff/MMO-CPG/vault/internal/db"
)

// Request keys (issue #104). A client that removes something from a game and
// then loses the vault's answer cannot tell whether the vault acted. It sends
// the request again with the same Idempotency-Key, and the vault either does
// the work it never did or repeats the answer it already gave.
//
// Only a request that changed something is remembered. A refused one changed
// nothing, so sending it again is judged afresh.
const (
	requestKeyHeader = "Idempotency-Key"
	// requestKeysHeader is set on every response. A client retries only
	// against a vault that sends it, because an older vault would act twice.
	requestKeysHeader = "X-Request-Keys"
)

var validRequestKey = regexp.MustCompile(`^[A-Za-z0-9-]{16,64}$`)

func advertiseRequestKeys(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set(requestKeysHeader, "1")
		next.ServeHTTP(w, r)
	})
}

// requestKey is one request's key. A nil *requestKey is a request sent without
// one, and every method does nothing for it.
type requestKey struct {
	key  string
	hash string
}

// readRequestKey reads the key, if any, and binds it to the route and the
// decoded body. It answers the request itself and returns false if the key is
// malformed.
func readRequestKey(w http.ResponseWriter, r *http.Request, body any) (*requestKey, bool) {
	key := r.Header.Get(requestKeyHeader)
	if key == "" {
		return nil, true
	}
	if !validRequestKey.MatchString(key) {
		http.Error(w, "invalid idempotency key", http.StatusBadRequest)
		return nil, false
	}
	encoded, err := json.Marshal(body)
	if err != nil {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return nil, false
	}
	sum := sha256.Sum256(append([]byte(r.Method+" "+r.URL.Path+"\n"), encoded...))
	return &requestKey{key: key, hash: hex.EncodeToString(sum[:])}, true
}

// replay answers a request whose key has already been used and reports that it
// did. q must belong to the transaction that will do the work, so that two
// copies of one request cannot both pass this check.
//
// A key used by another player, or for a different request, is a 409: acting on
// it could create value twice.
func (k *requestKey) replay(ctx context.Context, w http.ResponseWriter, q *db.Queries, playerID string) bool {
	if k == nil {
		return false
	}
	row, err := q.GetRequestKey(ctx, k.key)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		return false
	case err != nil:
		log.Printf("look up request key for player %s: %v", playerID, err)
		http.Error(w, "failed to check request", http.StatusInternalServerError)
	case row.PlayerID != playerID || row.RequestHash != k.hash:
		http.Error(w, "idempotency key already used for another request", http.StatusConflict)
	default:
		writeJSON(w, json.RawMessage(row.ResponseJson))
	}
	return true
}

// record remembers the answer. Call it inside the transaction that did the
// work, before committing.
func (k *requestKey) record(ctx context.Context, q *db.Queries, playerID string, response any) error {
	if k == nil {
		return nil
	}
	encoded, err := json.Marshal(response)
	if err != nil {
		return err
	}
	return q.CreateRequestKey(ctx, db.CreateRequestKeyParams{
		RequestKey: k.key, PlayerID: playerID, RequestHash: k.hash, ResponseJson: string(encoded),
	})
}
