// Downloading the whole vault and putting a downloaded copy back.
import { cookie, signedInRecently } from "../auth";
import { BadBackup, makeBackup, restoreBackup, totals, type Totals } from "../backupformat";
import { HttpError, json, parseJson, readText } from "../http";
import type { Ctx, Route } from "../router";
import { migrations } from "../schema.gen";

const admin = { surface: "admin", access: "admin" } as const;

/** Far past what a vault of friends holds, and still safe to parse in one object. */
export const maxRestoreBytes = 32 << 20;

const summary = (t: Totals) => `${t.players} players, ${t.items} items (${t.units} in all), ${t.coins} coins`;

/** Who is asking, read before a restore can take their account away. */
const whoIs = (ctx: Ctx) => ({
  id: ctx.caller!.playerId,
  discordId: ctx.db.first<{ discord_id: string | null }>("SELECT discord_id FROM players WHERE id = ?", ctx.caller!.playerId)!
    .discord_id,
});

function record(ctx: Ctx, who: ReturnType<typeof whoIs>, action: string, detail: string): void {
  ctx.db.run(
    "INSERT INTO admin_log (admin_player_id, admin_discord_id, action, detail) VALUES (?, ?, ?, ?)",
    who.id,
    who.discordId,
    action,
    detail,
  );
}

/** Whether there is anything a restore could destroy. */
const holdsSomething = (ctx: Ctx) =>
  ctx.db.first("SELECT 1 AS one FROM canonical_items UNION ALL SELECT 1 FROM wallet_transactions LIMIT 1") !== undefined;

function download(ctx: Ctx): Response {
  const backup = ctx.tx(() => {
    record(ctx, whoIs(ctx), "Downloaded a backup", summary(totals(ctx.storage)));
    return makeBackup(ctx.storage, new Date());
  });
  const name = `vault-backup-${backup.madeAt.slice(0, 19).replace(/:/g, "-")}.json`;
  return json(backup, 200, { "Content-Disposition": `attachment; filename="${name}"`, "Cache-Control": "no-store" });
}

/** What the vault holds now, to set beside a file before restoring it. */
function status(ctx: Ctx): Response {
  return json({ totals: totals(ctx.storage), empty: !holdsSomething(ctx) });
}

/**
 * Replaces the vault with a backup, for an administrator who just signed in. A vault that holds items or coin history is
 * replaced only with ?replace=yes. Everyone, the administrator included, has to
 * sign in again afterwards.
 */
async function restore(ctx: Ctx): Promise<Response> {
  // A file decides who can sign in afterwards, so an old or borrowed session is not enough.
  if (!signedInRecently(ctx.db, cookie(ctx.request, "session"))) {
    throw new HttpError(403, "sign in again first, then restore");
  }
  const file = parseJson(await readText(ctx.request, maxRestoreBytes));
  const replace = ctx.url.searchParams.get("replace") === "yes";
  const restored = ctx.tx(() => {
    if (!replace && holdsSomething(ctx)) {
      throw new HttpError(409, "this vault is not empty, so nothing was restored. Say that you want to replace it.");
    }
    const who = whoIs(ctx);
    const had = summary(totals(ctx.storage));
    try {
      restoreBackup(ctx.storage, migrations, file);
    } catch (error) {
      // Whatever was wrong, the throw leaves the vault as it was.
      console.error(`restore: ${error}`);
      const reason = error instanceof BadBackup ? error.message : "the file does not fit this vault";
      throw new HttpError(400, `nothing was restored: ${reason}`);
    }
    const now = totals(ctx.storage);
    record(ctx, who, "Restored a backup", `from ${(file as { madeAt?: unknown }).madeAt}: ${summary(now)}; before it, ${had}`);
    return now;
  });
  console.log("admin restored a backup");
  return json({ totals: restored });
}

export const routes: Route[] = [
  { ...admin, method: "GET", path: "/admin/backup", handler: download },
  { ...admin, method: "GET", path: "/admin/backup/status", handler: status },
  { ...admin, method: "POST", path: "/admin/restore", handler: restore },
];
