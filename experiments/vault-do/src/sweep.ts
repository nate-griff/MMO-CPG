// Port of vault/internal/reconcile/abandon.go.
import type { Db } from "./db";
import type { SessionRow } from "./model";

export const heartbeatTimeoutMs = 5 * 60_000;
export const neverHeartbeatTimeoutMs = 60 * 60_000;

/** The same text form CURRENT_TIMESTAMP writes, so that comparing text compares times. */
const sqlTime = (ms: number) => new Date(ms).toISOString().slice(0, 19).replace("T", " ");

const stale = `status = 'Active' AND ended_at IS NULL AND (
  (last_heartbeat_at IS NOT NULL AND last_heartbeat_at < ?1)
  OR (last_heartbeat_at IS NULL AND started_at < ?2))`;

export function sweep(db: Db, transaction: <T>(work: () => T) => T, now: number, startedAt: number): number {
  const heartbeatCutoff = sqlTime(
    now - startedAt < heartbeatTimeoutMs ? startedAt - heartbeatTimeoutMs : now - heartbeatTimeoutMs,
  );
  const neverCutoff = sqlTime(now - neverHeartbeatTimeoutMs);
  const candidates = db.all<{ id: string }>(
    `SELECT id FROM checkout_sessions WHERE ${stale}`,
    heartbeatCutoff,
    neverCutoff,
  );
  let swept = 0;
  for (const { id } of candidates) {
    try {
      const flipped = transaction(() => {
        const session = db.first<SessionRow>(
          `UPDATE checkout_sessions SET status = 'Abandoned' WHERE id = ?3 AND ${stale} RETURNING *`,
          heartbeatCutoff,
          neverCutoff,
          id,
        );
        if (!session) return false;
        const state = session.last_heartbeat_at === null ? "Stored" : "Locked";
        for (const itemId of (JSON.parse(session.item_ids_json) as string[] | null) ?? []) {
          db.run(
            state === "Stored"
              ? `UPDATE canonical_items SET vault_state = 'Stored', checked_out_to_game_id = NULL,
                 checked_out_to_session_id = NULL WHERE id = ? AND vault_state = 'CheckedOut'`
              : "UPDATE canonical_items SET vault_state = 'Locked' WHERE id = ? AND vault_state = 'CheckedOut'",
            itemId,
          );
        }
        return true;
      });
      if (flipped) swept++;
    } catch (error) {
      console.log(`abandon sweep: sweeping session ${id}: ${error}`);
    }
  }
  return swept;
}
