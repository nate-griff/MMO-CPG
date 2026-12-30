// Who may use this vault: the allowlist, and the people waiting to get on it.
// An entry is named by its account ID, or by a Discord ID that has no account yet.
import { createPlayer, forgetUnapproved } from "../accounts";
import { logAdmin } from "../adminlog";
import type { Db } from "../db";
import { isAdmin } from "../env";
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

interface AccountRequestRow {
  account_id: string;
  username: string;
  requested_at: string;
  last_attempt_at: string;
}

/** One line of the allowlist. An entry without an account ID is a Discord ID that has not signed in. */
interface Entry {
  accountId: string | null;
  discordId: string | null;
  username: string | null;
  avatarUrl: string | null;
  admin: boolean;
  passkeys: number;
  suspended: boolean;
  added: string;
  links: LinkRow[];
}

function list({ db, env }: Ctx): Response {
  const accounts = db.all<PlayerRow>("SELECT * FROM players");
  const byDiscord = new Map(accounts.flatMap((row) => (row.discord_id === null ? [] : [[row.discord_id, row] as const])));
  const byId = new Map(accounts.map((row) => [row.id, row]));
  const requests = new Map(
    db
      .all<RequestRow>(
        "SELECT * FROM access_requests WHERE last_attempt_at >= datetime('now', '-30 days') ORDER BY requested_at, discord_id",
      )
      .map((row) => [row.discord_id, row]),
  );
  const invites = new Map(
    db
      .all<{ discord_id: string; added_at: string }>("SELECT discord_id, added_at FROM allowed_players")
      .map((row) => [row.discord_id, row.added_at]),
  );
  const passkeys = new Map(
    db
      .all<{ account_id: string; n: number }>("SELECT account_id, COUNT(*) AS n FROM passkeys GROUP BY account_id")
      .map((row) => [row.account_id, row.n]),
  );

  // Accounts that are in. An administrator needs no approval: theirs dates from their first sign-in.
  const addedAt = (player: PlayerRow) =>
    player.allowed_at ?? invites.get(player.discord_id ?? "") ?? (isAdmin(env, player) ? player.created_at : undefined);
  const links = liveLinks(db);
  const suspended = new Set(db.all<{ player_id: string }>("SELECT player_id FROM suspensions").map((row) => row.player_id));
  const players = accounts.flatMap((player): Entry | Entry[] => {
    const added = addedAt(player);
    if (added === undefined) return [];
    return {
      accountId: player.id,
      discordId: player.discord_id,
      username: player.username,
      avatarUrl: player.avatar_url,
      admin: isAdmin(env, player),
      added,
      passkeys: passkeys.get(player.id) ?? 0,
      suspended: suspended.has(player.id),
      links: links.get(player.id) ?? [],
    };
  });
  // Discord IDs approved before their first sign-in. A request holds the only name the vault has.
  for (const [discordId, added] of invites) {
    if (byDiscord.has(discordId)) continue;
    const request = requests.get(discordId);
    players.push({
      accountId: null,
      discordId,
      username: request?.username ?? null,
      avatarUrl: request?.avatar_url ?? null,
      admin: isAdmin(env, { id: "", discord_id: discordId }),
      added,
      passkeys: 0,
      suspended: false,
      links: [],
    });
  }
  const key = (player: { accountId: string | null; discordId: string | null }) => player.discordId ?? player.accountId!;
  players.sort((a, b) => (a.added < b.added || (a.added === b.added && key(a) < key(b)) ? -1 : 1));

  const approved = (player: PlayerRow | undefined) => player !== undefined && addedAt(player) !== undefined;
  const waiting: { accountId: string | null; discordId: string | null; [field: string]: unknown }[] = [...requests.values()]
    .filter(
      (row) =>
        !invites.has(row.discord_id) &&
        !isAdmin(env, { id: byDiscord.get(row.discord_id)?.id ?? "", discord_id: row.discord_id }) &&
        !approved(byDiscord.get(row.discord_id)),
    )
    .map((row) => ({
      accountId: byDiscord.get(row.discord_id)?.id ?? null,
      discordId: row.discord_id,
      username: row.username,
      avatarUrl: row.avatar_url,
      requestedAt: rfc3339(row.requested_at),
      lastAttemptAt: rfc3339(row.last_attempt_at),
    }));
  const listedAlready = new Set(waiting.map((row) => row.accountId));
  for (const row of db.all<AccountRequestRow>(
    "SELECT * FROM account_requests WHERE last_attempt_at >= datetime('now', '-30 days') ORDER BY requested_at, account_id",
  )) {
    const player = byId.get(row.account_id);
    if (approved(player) || listedAlready.has(row.account_id)) continue;
    waiting.push({
      accountId: row.account_id,
      discordId: player?.discord_id ?? null,
      username: player?.username ?? row.username,
      avatarUrl: player?.avatar_url ?? null,
      requestedAt: rfc3339(row.requested_at),
      lastAttemptAt: rfc3339(row.last_attempt_at),
    });
  }

  return json({
    players: players.map(({ added, links, ...player }) => ({
      ...player,
      addedAt: rfc3339(added),
      links: links.map((link) => ({
        kind: link.kind,
        gameId: link.game_id,
        serverName: link.server_name,
        subjectId: link.subject_id || null,
        subjectName: link.subject_name || null,
        createdAt: rfc3339(link.created_at),
        lastUsedAt: link.last_used_at === null ? null : rfc3339(link.last_used_at),
      })),
    })),
    requests: waiting,
  });
}

const discordId = /^[0-9]{1,32}$/;

/** The account an ID names, whether it is the account's own or its Discord ID. */
const playerNamed = (db: Db, id: string) => db.first<PlayerRow>("SELECT * FROM players WHERE id = ?1 OR discord_id = ?1", id);

const inviteDiscord = (ctx: Ctx, id: string) =>
  ctx.db.change(
    `INSERT INTO allowed_players (discord_id, added_by) VALUES (?, (SELECT COALESCE(discord_id, id) FROM players WHERE id = ?))
     ON CONFLICT (discord_id) DO NOTHING`,
    id,
    ctx.caller!.playerId,
  );

/**
 * Approves a request, or adds a Discord ID that has not tried yet. A Discord
 * request stays until they sign in, hidden, because it holds the only name the
 * vault has.
 */
async function add(ctx: Ctx): Promise<Response> {
  const body = await readObject(ctx.request);
  const accountId = (field(body, "accountId", isString) ?? "").trim();
  const discord = (field(body, "discordId", isString) ?? "").trim();
  if (accountId === "" && !discordId.test(discord)) throw new HttpError(400, "a Discord ID is 1 to 32 digits");
  const name = accountId === "" ? `Discord ID ${discord}` : `account ${accountId}`;
  ctx.tx(() => {
    let changed = 0;
    if (accountId === "") {
      changed = inviteDiscord(ctx, discord);
    } else {
      let player = ctx.db.first<PlayerRow>("SELECT * FROM players WHERE id = ?", accountId);
      const request = ctx.db.first<{ username: string }>("SELECT username FROM account_requests WHERE account_id = ?", accountId);
      if (!player) {
        if (!request) throw new HttpError(404, "that request is gone");
        player = createPlayer(ctx.db, { id: accountId, discordId: null, username: request.username });
      }
      changed = ctx.db.change("UPDATE players SET allowed_at = CURRENT_TIMESTAMP WHERE id = ? AND allowed_at IS NULL", player.id);
      ctx.db.run("DELETE FROM account_requests WHERE account_id = ?", player.id);
      if (player.discord_id !== null) ctx.db.run("DELETE FROM access_requests WHERE discord_id = ?", player.discord_id);
    }
    if (changed > 0) logAdmin(ctx, "Allowed a player", name);
  });
  console.log(`admin allowed ${name}`);
  return empty();
}

/** Their items, coins and links are kept, but nothing they hold gets them in. */
function remove(ctx: Ctx): Response {
  const id = ctx.params.id!;
  ctx.tx(() => {
    const player = playerNamed(ctx.db, id);
    const discord = player ? player.discord_id : id;
    if (isAdmin(ctx.env, player ?? { id, discord_id: id })) {
      throw new HttpError(400, "an administrator cannot be removed here: take them out of ADMIN_DISCORD_IDS or ADMIN_PLAYER_IDS first");
    }
    let removed = 0;
    if (discord !== null) removed += ctx.db.change("DELETE FROM allowed_players WHERE discord_id = ?", discord);
    if (player) removed += ctx.db.change("UPDATE players SET allowed_at = NULL WHERE id = ? AND allowed_at IS NOT NULL", player.id);
    if (removed === 0) throw new HttpError(404, "that player is not on the list");
    if (player) {
      ctx.db.run("DELETE FROM web_sessions WHERE player_id = ?", player.id);
      ctx.db.run("DELETE FROM account_requests WHERE account_id = ?", player.id);
    }
    // Or an approved request that was never used would be waiting again.
    if (discord !== null) ctx.db.run("DELETE FROM access_requests WHERE discord_id = ?", discord);
    logAdmin(ctx, "Removed a player", player ? `account ${player.id}` : `Discord ID ${id}`);
  });
  console.log(`admin removed ${id}`);
  return empty();
}

/** They may ask again by signing in again, except a new passkey account, which has to be made again. */
function dismiss(ctx: Ctx): Response {
  const id = ctx.params.id!;
  ctx.tx(() => {
    const player = playerNamed(ctx.db, id);
    const accountId = player?.id ?? id;
    const discord = player ? player.discord_id : id;
    let removed = ctx.db.change("DELETE FROM account_requests WHERE account_id = ?", accountId);
    if (discord !== null) removed += ctx.db.change("DELETE FROM access_requests WHERE discord_id = ?", discord);
    if (removed === 0) throw new HttpError(404, "that request is gone");
    forgetUnapproved(ctx.db);
    logAdmin(ctx, "Dismissed an access request", player ? `account ${player.id}` : discordId.test(id) ? `Discord ID ${id}` : `account ${id}`);
  });
  console.log(`admin dismissed the request of ${id}`);
  return empty();
}

export const routes: Route[] = [
  { ...admin, method: "GET", path: "/admin/players", handler: list },
  { ...admin, method: "POST", path: "/admin/players", handler: add },
  { ...admin, method: "DELETE", path: "/admin/players/:id", handler: remove },
  { ...admin, method: "DELETE", path: "/admin/access-requests/:id", handler: dismiss },
];
