// The abandoned-checkout sweeper (Go's internal/reconcile). The object's one
// alarm runs it, and it is set only while something is checked out, so that an
// idle object sleeps.
import type { Db } from "./db";
import { sqlTime } from "./time";

export const sweepIntervalMs = 60_000;

/** A game that has called in and then stays silent this long is gone. */
const heartbeatTimeoutMs = 5 * 60_000;
/** A checkout no game ever picked up, such as one made on the dashboard, waits this long. */
const neverHeartbeatTimeoutMs = 60 * 60_000;

const stale = `status = 'Active' AND ended_at IS NULL AND (
  (last_heartbeat_at IS NOT NULL AND last_heartbeat_at < ?1)
  OR (last_heartbeat_at IS NULL AND started_at < ?2))`;

/** While games get time to call in again after an outage, only silence from before it counts. */
interface Grace {
  until: number;
  cutoff: number;
}

function getMeta(db: Db, key: string): string | undefined {
  return db.first<{ value: string }>("SELECT value FROM meta WHERE key = ?", key)?.value;
}

function setMeta(db: Db, key: string, value: string): void {
  db.run("INSERT INTO meta (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = excluded.value", key, value);
}

/** Whether the alarm has anything left to do. */
export function hasSweepWork(db: Db): boolean {
  return db.first("SELECT 1 AS one FROM checkout_sessions WHERE status = 'Active' AND ended_at IS NULL LIMIT 1") !== undefined;
}

/** Called when the alarm is set after having been off. That gap was no outage. */
export function onArm(db: Db, now: number): void {
  setMeta(db, "last_sweep_at", String(now));
}

/**
 * The time a heartbeat must be newer than, and a note of this sweep. An object
 * restarts often, so its start time says nothing about an outage. A sweep that
 * comes much too late does: heartbeats could not arrive then either.
 */
function heartbeatCutoff(db: Db, now: number): number {
  const last = Number(getMeta(db, "last_sweep_at") ?? now);
  const saved = getMeta(db, "sweep_grace");
  let grace = saved === undefined ? undefined : (JSON.parse(saved) as Grace);
  if (now - last > 2 * sweepIntervalMs) {
    // An outage during a grace must not count the silence that grace excused.
    const cutoff = grace && last < grace.until ? grace.cutoff : last - heartbeatTimeoutMs;
    grace = { until: now + heartbeatTimeoutMs, cutoff };
    setMeta(db, "sweep_grace", JSON.stringify(grace));
  }
  setMeta(db, "last_sweep_at", String(now));
  return grace && now < grace.until ? grace.cutoff : now - heartbeatTimeoutMs;
}

/** One pass. Returns how many sessions were abandoned. */
export function sweep(db: Db, tx: <T>(work: () => T) => T, now: number): number {
  const cutoffs = [sqlTime(tx(() => heartbeatCutoff(db, now))), sqlTime(now - neverHeartbeatTimeoutMs)];
  let swept = 0;
  for (const { id } of db.all<{ id: string }>(`SELECT id FROM checkout_sessions WHERE ${stale}`, ...cutoffs)) {
    try {
      tx(() => abandon(db, id));
      swept++;
    } catch (error) {
      // One bad session must not keep the others from being swept.
      console.error(`abandon sweep: session ${id}: ${error}`);
    }
  }
  return swept;
}

function abandon(db: Db, sessionId: string): void {
  const session = db.first<{ item_ids_json: string; last_heartbeat_at: string | null }>(
    "UPDATE checkout_sessions SET status = 'Abandoned' WHERE id = ? RETURNING item_ids_json, last_heartbeat_at",
    sessionId,
  )!;
  // A mod heartbeats before it hands out the first item, so without a heartbeat
  // nothing reached a game. Otherwise nobody knows, and an administrator settles it.
  const update =
    session.last_heartbeat_at === null
      ? `UPDATE canonical_items SET vault_state = 'Stored', checked_out_to_game_id = NULL,
         checked_out_to_session_id = NULL WHERE id = ? AND vault_state = 'CheckedOut'`
      : "UPDATE canonical_items SET vault_state = 'Locked' WHERE id = ? AND vault_state = 'CheckedOut'";
  for (const itemId of (JSON.parse(session.item_ids_json) as string[] | null) ?? []) db.run(update, itemId);
}
