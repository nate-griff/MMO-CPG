// The record of what administrators changed. Write it in the same transaction
// as the change. Never put a secret or a code in it.
import type { Ctx } from "./router";

const maxDetail = 4_000;

export function logAdmin(ctx: Ctx, action: string, detail: string): void {
  ctx.db.run(
    `INSERT INTO admin_log (admin_player_id, admin_discord_id, action, detail)
     VALUES (?, (SELECT discord_id FROM players WHERE id = ?), ?, ?)`,
    ctx.caller!.playerId,
    ctx.caller!.playerId,
    action,
    detail.length > maxDetail ? `${detail.slice(0, maxDetail)}…` : detail,
  );
}

type Row = object;

const show = (value: unknown) => (value === undefined || value === null ? "none" : String(value));

/** The fields that differ, such as "buyPrice 7 -> 8". */
export function changedFields(before: Row, after: Row): string {
  const was = before as Record<string, unknown>;
  const is = after as Record<string, unknown>;
  return [...new Set([...Object.keys(was), ...Object.keys(is)])]
    .filter((name) => was[name] !== is[name])
    .map((name) => `${name} ${show(was[name])} -> ${show(is[name])}`)
    .join(", ");
}

/** What a full replace of a list did to it, row by row. */
export function changedRows<T extends Row>(before: T[], after: T[], key: (row: T) => string): string {
  const old = new Map(before.map((row) => [key(row), row]));
  const kept = new Set(after.map(key));
  const added = after.filter((row) => !old.has(key(row))).map(key);
  const removed = before.map(key).filter((name) => !kept.has(name));
  const changed = after.flatMap((row) => {
    const previous = old.get(key(row));
    const fields = previous ? changedFields(previous, row) : "";
    return fields ? [`${key(row)} (${fields})`] : [];
  });
  return (
    [
      added.length > 0 ? `added ${added.join(", ")}` : "",
      removed.length > 0 ? `removed ${removed.join(", ")}` : "",
      changed.length > 0 ? `changed ${changed.join(", ")}` : "",
    ]
      .filter(Boolean)
      .join("; ") || "no changes"
  );
}
