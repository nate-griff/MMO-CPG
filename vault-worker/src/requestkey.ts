// Retried requests (Go's requestkey.go). A request that carries an
// Idempotency-Key and changed something is remembered in the same transaction,
// so sending it again returns the first answer. Call replay and record inside
// the handler's transaction. Keys are never pruned.
import type { Db } from "./db";
import { sha256Hex } from "./hash";
import { HttpError, json } from "./http";

export interface RequestKey {
  /** The stored answer, if this key was already used for this request. Throws 409 if used for another. */
  replay(db: Db, playerId: string): Response | undefined;
  record(db: Db, playerId: string, response: unknown): void;
}

const valid = /^[A-Za-z0-9-]{16,64}$/;

/** `body` must be the decoded request, with its fields in a fixed order. */
export function requestKey(request: Request, body: unknown): RequestKey | undefined {
  const key = request.headers.get("Idempotency-Key");
  if (!key) return undefined;
  if (!valid.test(key)) throw new HttpError(400, "invalid idempotency key");
  const hash = sha256Hex(`${request.method} ${new URL(request.url).pathname}\n${JSON.stringify(body)}`);
  return {
    replay(db, playerId) {
      const row = db.first<{ player_id: string; request_hash: string; response_json: string }>(
        "SELECT player_id, request_hash, response_json FROM request_keys WHERE request_key = ?",
        key,
      );
      if (!row) return undefined;
      if (row.player_id !== playerId || row.request_hash !== hash) {
        throw new HttpError(409, "idempotency key already used for another request");
      }
      return json(JSON.parse(row.response_json));
    },
    record(db, playerId, response) {
      db.run(
        "INSERT INTO request_keys (request_key, player_id, request_hash, response_json) VALUES (?, ?, ?, ?)",
        key,
        playerId,
        hash,
        JSON.stringify(response),
      );
    },
  };
}
