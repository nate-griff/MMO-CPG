// Who may use this vault: the allowlist, and the people waiting to get on it.
import { logAdmin } from "../adminlog";
import type { Db } from "../db";
import { adminIds } from "../env";
import { empty, field, HttpError, isString, json, readObject } from "../http";
import type { PlayerRow } from "../model";
import type { Ctx, Route } from "../router";
import { rfc3339 } from "../time";

const admin = { surface: "admin", access: "admin" } as const;

interface LinkRow {
  player_id: string;
  kind: "server" | "mod";
  game_id: string;
  server_name: string | null;
  subject_id: string | null;
  subject_name: string | null;
  created_at: string;
  last_used_at: string | null;
}

/** Every link that still works, by player. A mod's subject is what the mod said, unverified. */
function liveLinks(db: Db): Map<string, LinkRow[]> {
  const rows = db.all<LinkRow>(
    `SELECT g.player_id, 'server' AS kind, s.game_id, s.name AS server_name, g.subject_id, g.subject_name,
       g.created_at, g.last_used_at
     FROM server_grants g JOIN game_servers s ON s.id = g.server_id
     WHERE g.revoked_at IS NULL AND s.revoked_at IS NULL
       AND COALESCE(g.last_used_at, g.created_at) > datetime('now', '-90 days')
     UNION ALL
     SELECT player_id, 'mod', game_id, NULL, subject_id, subject_name, created_at, last_used_at
     FROM adapter_tokens
     WHERE revoked_at IS NULL AND COALESCE(last_used_at, created_at) > datetime('now', '-90 days')
     ORDER BY 7, 3, 2`,
  );
  const links = new Map<string, LinkRow[]>();
  for (const row of rows) {
    const mine = links.get(row.player_id);
    if (mine) mine.push(row);
    else links.set(row.player_id, [row]);
  }
  return links;
}

interface RequestRow {
  discord_id: string;
  username: string;
  avatar_url: string | null;
  requested_at: string;
  last_attempt_at: string;
}

function list({ db, env }: Ctx): Response {
  const admins = adminIds(env);
  const accounts = new Map(db.all<PlayerRow>("SELECT * FROM players").map((row) => [row.discord_id, row]));
  const requests = new Map(
    db
      .all<RequestRow>(
        "SELECT * FROM access_requests WHERE last_attempt_at >= datetime('now', '-30 days') ORDER BY requested_at, discord_id",
      )
      .map((row) => [row.discord_id, row]),
  );
  const added = new Map(
    db
      .all<{ discord_id: string; added_at: string }>("SELECT discord_id, added_at FROM allowed_players")
      .map((row) => [row.discord_id, row.added_at]),
  );
  // An administrator needs no entry. Theirs dates from their first sign-in.
  for (const id of admins) {
    const account = accounts.get(id);
    if (account && !added.has(id)) added.set(id, account.created_at);
  }

  const links = liveLinks(db);
  const suspended = new Set(db.all<{ player_id: string }>("SELECT player_id FROM suspensions").map((row) => row.player_id));
  const players = [...added]
    .sort(([a, aTime], [b, bTime]) => (aTime < bTime || (aTime === bTime && a < b) ? -1 : 1))
    .map(([discordId, addedAt]) => {
      const account = accounts.get(discordId);
      // Someone approved who has not signed in since is known only from their request.
      const profile = account ?? requests.get(discordId);
      return {
        discordId,
        /** Missing until they first sign in. */
        playerId: account?.id ?? null,
        suspended: account !== undefined && suspended.has(account.id),
        username: profile?.username ?? null,
        avatarUrl: profile?.avatar_url ?? null,
        admin: admins.has(discordId),
        addedAt: rfc3339(addedAt),
        links: ((account && links.get(account.id)) ?? []).map((link) => ({
          kind: link.kind,
          gameId: link.game_id,
          serverName: link.server_name,
          subjectId: link.subject_id || null,
          subjectName: link.subject_name || null,
          createdAt: rfc3339(link.created_at),
          lastUsedAt: link.last_used_at === null ? null : rfc3339(link.last_used_at),
        })),
      };
    });

  return json({
    players,
    requests: [...requests.values()]
      .filter((row) => !added.has(row.discord_id) && !admins.has(row.discord_id))
      .map((row) => ({
        discordId: row.discord_id,
        username: row.username,
        avatarUrl: row.avatar_url,
        requestedAt: rfc3339(row.requested_at),
        lastAttemptAt: rfc3339(row.last_attempt_at),
      })),
  });
}

/**
 * Approves a request or adds someone who has not tried yet. The request stays
 * until they sign in, hidden, because it holds the only name the vault has.
 */
async function add(ctx: Ctx): Promise<Response> {
  const discordId = (field(await readObject(ctx.request), "discordId", isString) ?? "").trim();
  if (!/^[0-9]{1,32}$/.test(discordId)) throw new HttpError(400, "a Discord ID is 1 to 32 digits");
  ctx.tx(() => {
    const added = ctx.db.change(
      `INSERT INTO allowed_players (discord_id, added_by) VALUES (?, (SELECT discord_id FROM players WHERE id = ?))
       ON CONFLICT (discord_id) DO NOTHING`,
      discordId,
      ctx.caller!.playerId,
    );
    if (added > 0) logAdmin(ctx, "Allowed a player", `Discord ID ${discordId}`);
  });
  console.log(`admin allowed Discord ID ${discordId}`);
  return empty();
}

/** Their items, coins and links are kept, but nothing they hold gets them in. */
function remove(ctx: Ctx): Response {
  const discordId = ctx.params.discordId!;
  if (adminIds(ctx.env).has(discordId)) {
    throw new HttpError(400, "an administrator cannot be removed here: take them out of ADMIN_DISCORD_IDS first");
  }
  ctx.tx(() => {
    if (ctx.db.change("DELETE FROM allowed_players WHERE discord_id = ?", discordId) === 0) {
      throw new HttpError(404, "that player is not on the list");
    }
    ctx.db.run("DELETE FROM web_sessions WHERE player_id IN (SELECT id FROM players WHERE discord_id = ?)", discordId);
    // Or an approved request that was never used would be waiting again.
    ctx.db.run("DELETE FROM access_requests WHERE discord_id = ?", discordId);
    logAdmin(ctx, "Removed a player", `Discord ID ${discordId}`);
  });
  console.log(`admin removed Discord ID ${discordId}`);
  return empty();
}

/** They may ask again by signing in again. */
function dismiss(ctx: Ctx): Response {
  const discordId = ctx.params.discordId!;
  ctx.tx(() => {
    if (ctx.db.change("DELETE FROM access_requests WHERE discord_id = ?", discordId) === 0) {
      throw new HttpError(404, "that request is gone");
    }
    logAdmin(ctx, "Dismissed an access request", `Discord ID ${discordId}`);
  });
  console.log(`admin dismissed the request of Discord ID ${discordId}`);
  return empty();
}

export const routes: Route[] = [
  { ...admin, method: "GET", path: "/admin/players", handler: list },
  { ...admin, method: "POST", path: "/admin/players", handler: add },
  { ...admin, method: "DELETE", path: "/admin/players/:discordId", handler: remove },
  { ...admin, method: "DELETE", path: "/admin/access-requests/:discordId", handler: dismiss },
];
