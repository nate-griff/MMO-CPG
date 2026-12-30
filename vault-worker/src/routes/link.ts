// Linking a player's own mod (a code that becomes a token) and game servers (a
// code that becomes an approval), and ending those links. The two kinds of code
// live in separate tables so that a server's code can never become a token.
import type { Db } from "../db";
import { newToken, randomHex } from "../hash";
import { HttpError, empty, field, invalidBody, isString, json, parseJson, asObject, readObject, readText } from "../http";
import type { Ctx, Route } from "../router";
import { rfc3339, sqlTime } from "../time";

const linkMs = 10 * 60_000;
const defaultLinkGame = "minecraft";
const maxGameIdBytes = 64;
const maxDisplayNameLength = 64;

const tooMany = () => new HttpError(429, "too many requests");
const usedUp = () => new HttpError(410, "code already used or expired");
const badCode = () => new HttpError(400, "invalid or expired code");

/** It travels in URLs, so only characters that need no escaping there. */
const validSubjectId = (id: string) => /^[A-Za-z0-9_-]{1,64}$/.test(id);

/** Refuses characters that do not print, which could make a name read as something else. */
export function validDisplayName(name: string): boolean {
  return name.trim() !== "" && [...name].length <= maxDisplayNameLength && /^[\p{L}\p{M}\p{N}\p{P}\p{S} ]*$/u.test(name);
}

/** 64 random bits: people type it, and until it is used it is as good as a token. */
const newCode = () => randomHex(8);

const text = (body: Record<string, unknown>, name: string) => field(body, name, isString) ?? "";

async function readCode(ctx: Ctx): Promise<{ code: string; body: Record<string, unknown> }> {
  const body = await readObject(ctx.request);
  const code = text(body, "code");
  if (code === "") throw invalidBody();
  return { code, body };
}

/** Nothing sweeps old codes, so making a new one does. A day keeps "expired" apart from "unknown". */
function clearOldCodes(db: Db): void {
  db.run("DELETE FROM device_links WHERE expires_at < datetime('now', '-1 day')");
  db.run("DELETE FROM server_link_codes WHERE expires_at < datetime('now', '-1 day')");
}

async function startMod(ctx: Ctx): Promise<Response> {
  if (!ctx.limiters.linkStart.allow(ctx.request.headers.get("CF-Connecting-IP") ?? "")) throw tooMany();
  // The first Minecraft mod sends no body.
  const raw = await readText(ctx.request);
  const body = raw.trim() === "" ? {} : asObject(parseJson(raw));
  const gameId = text(body, "gameId") || defaultLinkGame;
  if (new TextEncoder().encode(gameId).length > maxGameIdBytes) throw invalidBody();
  // What the mod says about itself. Nobody checks it, so it is only ever shown,
  // and a value that cannot be shown is left out rather than stopping the link.
  const id = text(body, "subjectId");
  const name = text(body, "subjectName");
  const subjectId = validSubjectId(id) ? id : null;
  const subjectName = validDisplayName(name) ? name : null;

  const code = newCode();
  const expiresAt = sqlTime(Date.now() + linkMs);
  ctx.tx(() => {
    clearOldCodes(ctx.db);
    ctx.db.run(
      "INSERT INTO device_links (code, expires_at, game_id, subject_id, subject_name) VALUES (?, ?, ?, ?, ?)",
      code, expiresAt, gameId, subjectId, subjectName,
    );
  });
  return json({ code, expiresAt: rfc3339(expiresAt) });
}

interface ModLink {
  player_id: string;
  status: string;
  game_id: string;
  subject_id: string | null;
  subject_name: string | null;
  expired: number;
}

const modLink = (db: Db, code: string) =>
  db.first<ModLink>(
    `SELECT player_id, status, game_id, subject_id, subject_name, expires_at <= CURRENT_TIMESTAMP AS expired
     FROM device_links WHERE code = ?`,
    code,
  );

/** 202 until the player approves, then the token, once. */
async function pollMod(ctx: Ctx): Promise<Response> {
  if (!ctx.limiters.linkPoll.allow(ctx.request.headers.get("CF-Connecting-IP") ?? "")) throw tooMany();
  const { code } = await readCode(ctx);
  const { db } = ctx;
  return ctx.tx(() => {
    const link = modLink(db, code);
    if (!link) throw new HttpError(404, "unknown code");
    if (link.expired) throw usedUp();
    if (link.status === "Pending") return json({ status: "pending" }, 202);
    if (link.status !== "Confirmed") throw usedUp();
    const { raw, hash } = newToken();
    db.run(
      "INSERT INTO adapter_tokens (token_hash, player_id, label, game_id, subject_id, subject_name) VALUES (?, ?, ?, ?, ?, ?)",
      hash, link.player_id, `${link.game_id} mod`, link.game_id, link.subject_id, link.subject_name,
    );
    db.run("UPDATE device_links SET status = 'Claimed' WHERE code = ?", code);
    return json({ token: raw, playerId: link.player_id });
  });
}

interface PendingServerCode {
  server_id: string;
  server_name: string;
  game_id: string;
  subject_id: string;
  subject_name: string;
}

const pendingServerCode = (db: Db, code: string) =>
  db.first<PendingServerCode>(
    `SELECT c.server_id, s.name AS server_name, s.game_id, c.subject_id, c.subject_name
     FROM server_link_codes c JOIN game_servers s ON s.id = c.server_id
     WHERE c.code = ? AND c.status = 'Pending' AND c.expires_at > CURRENT_TIMESTAMP AND s.revoked_at IS NULL`,
    code,
  );

/** What a code would approve. Changes nothing. */
async function preview(ctx: Ctx): Promise<Response> {
  const { code } = await readCode(ctx);
  const server = pendingServerCode(ctx.db, code);
  if (server) {
    return json({
      kind: "server",
      gameId: server.game_id,
      serverId: server.server_id,
      serverName: server.server_name,
      subjectId: server.subject_id,
      subjectName: server.subject_name,
    });
  }
  const link = modLink(ctx.db, code);
  if (!link || link.status !== "Pending" || link.expired) throw badCode();
  return json({ kind: "client", gameId: link.game_id });
}

/**
 * Approves a code of either kind. A server's code must come with the server and
 * game account that the preview showed, so that nobody approves one unseen.
 */
async function confirm(ctx: Ctx): Promise<Response> {
  const { code, body } = await readCode(ctx);
  const serverId = text(body, "serverId");
  const subjectId = text(body, "subjectId");
  const { db } = ctx;
  const playerId = ctx.caller!.playerId;
  ctx.tx(() => {
    if (serverId === "" && subjectId === "") {
      const approved = db.change(
        `UPDATE device_links SET player_id = ?, status = 'Confirmed'
         WHERE code = ? AND status = 'Pending' AND expires_at > CURRENT_TIMESTAMP`,
        playerId, code,
      );
      if (approved > 0) return;
      if (!pendingServerCode(db, code)) throw badCode();
      throw new HttpError(400, "this code links a game server: reload this page and enter it again");
    }

    const link = pendingServerCode(db, code);
    if (!link || link.server_id !== serverId || link.subject_id !== subjectId) throw badCode();
    db.run("UPDATE server_link_codes SET player_id = ?, status = 'Confirmed' WHERE code = ?", playerId, code);
    // One vault player per game account and one game account per vault player.
    db.run(
      `UPDATE server_grants SET revoked_at = CURRENT_TIMESTAMP
       WHERE server_id = ? AND (subject_id = ? OR player_id = ?) AND revoked_at IS NULL`,
      serverId, subjectId, playerId,
    );
    db.run(
      "INSERT INTO server_grants (server_id, player_id, subject_id, subject_name) VALUES (?, ?, ?, ?)",
      serverId, playerId, subjectId, link.subject_name,
    );
  });
  return empty();
}

async function startServer(ctx: Ctx): Promise<Response> {
  const body = await readObject(ctx.request);
  const subjectId = text(body, "subjectId");
  const subjectName = text(body, "subjectName");
  if (!validSubjectId(subjectId) || !validDisplayName(subjectName)) throw invalidBody();
  // One player pressing Link over and over holds up nobody else.
  if (!ctx.limiters.serverLinkStart.allow(`${ctx.serverId} ${subjectId}`)) throw tooMany();

  const code = newCode();
  const expiresAt = sqlTime(Date.now() + linkMs);
  ctx.tx(() => {
    clearOldCodes(ctx.db);
    ctx.db.run(
      "INSERT INTO server_link_codes (code, server_id, subject_id, subject_name, expires_at) VALUES (?, ?, ?, ?, ?)",
      code, ctx.serverId, subjectId, subjectName, expiresAt,
    );
  });
  return json({ code, expiresAt: rfc3339(expiresAt) });
}

const grantFor = (ctx: Ctx, subjectId: string) =>
  ctx.db.first<{ player_id: string; username: string }>(
    `SELECT g.player_id, p.username FROM server_grants g JOIN players p ON p.id = g.player_id
     WHERE g.server_id = ? AND g.subject_id = ? AND g.revoked_at IS NULL
       AND COALESCE(g.last_used_at, g.created_at) > datetime('now', '-90 days')`,
    ctx.serverId, subjectId,
  );

/** 202 until the player approves, then the player's id, once. */
async function pollServer(ctx: Ctx): Promise<Response> {
  const { code } = await readCode(ctx);
  return ctx.tx(() => {
    const link = ctx.db.first<{ subject_id: string; player_id: string | null; status: string; expired: number }>(
      `SELECT subject_id, player_id, status, expires_at <= CURRENT_TIMESTAMP AS expired
       FROM server_link_codes WHERE code = ? AND server_id = ?`,
      code, ctx.serverId,
    );
    if (!link) throw new HttpError(404, "unknown code");
    if (link.expired) throw usedUp();
    if (link.status === "Pending") return json({ status: "pending" }, 202);
    if (link.status !== "Confirmed") throw usedUp();
    // The player may have unlinked, or another account taken over, since.
    if (grantFor(ctx, link.subject_id)?.player_id !== link.player_id) throw usedUp();
    ctx.db.run("UPDATE server_link_codes SET status = 'Claimed' WHERE code = ?", code);
    return json({ playerId: link.player_id });
  });
}

function serverPlayer(ctx: Ctx): Response {
  const grant = grantFor(ctx, ctx.params.subjectId!);
  if (!grant) throw new HttpError(404, "not linked");
  return json({ playerId: grant.player_id, username: grant.username });
}

/** Succeeds when there is nothing to end, so that it can be sent again. */
function serverUnlink(ctx: Ctx): Response {
  const revoked = ctx.tx(() =>
    ctx.db.change(
      "UPDATE server_grants SET revoked_at = CURRENT_TIMESTAMP WHERE server_id = ? AND subject_id = ? AND revoked_at IS NULL",
      ctx.serverId, ctx.params.subjectId,
    ),
  );
  return json({ revoked });
}

function links(ctx: Ctx): Response {
  const rows = ctx.db.all<PendingServerCode & { created_at: string; last_used_at: string | null }>(
    `SELECT g.server_id, s.name AS server_name, s.game_id, g.subject_id, g.subject_name, g.created_at, g.last_used_at
     FROM server_grants g JOIN game_servers s ON s.id = g.server_id
     WHERE g.player_id = ? AND g.revoked_at IS NULL AND s.revoked_at IS NULL
       AND COALESCE(g.last_used_at, g.created_at) > datetime('now', '-90 days')
     ORDER BY g.created_at, g.server_id`,
    ctx.caller!.playerId,
  );
  return json(
    rows.map((row) => ({
      serverId: row.server_id,
      serverName: row.server_name,
      gameId: row.game_id,
      subjectId: row.subject_id,
      subjectName: row.subject_name,
      createdAt: rfc3339(row.created_at),
      lastUsedAt: row.last_used_at === null ? undefined : rfc3339(row.last_used_at),
    })),
  );
}

function removeLink(ctx: Ctx): Response {
  const revoked = ctx.tx(() =>
    ctx.db.change(
      "UPDATE server_grants SET revoked_at = CURRENT_TIMESTAMP WHERE server_id = ? AND player_id = ? AND revoked_at IS NULL",
      ctx.params.serverId, ctx.caller!.playerId,
    ),
  );
  if (revoked === 0) throw new HttpError(404, "not linked to this server");
  return empty();
}

/** Ends every link this player has. A game finds out on its next request. */
function revokeAll(ctx: Ctx): Response {
  const { db } = ctx;
  const playerId = ctx.caller!.playerId;
  const revoked = ctx.tx(() => {
    const tokens = db.change("UPDATE adapter_tokens SET revoked_at = CURRENT_TIMESTAMP WHERE player_id = ? AND revoked_at IS NULL", playerId);
    // An approved code that no mod has collected would still become a token.
    db.run("UPDATE device_links SET status = 'Expired' WHERE player_id = ? AND status = 'Confirmed'", playerId);
    return tokens + db.change("UPDATE server_grants SET revoked_at = CURRENT_TIMESTAMP WHERE player_id = ? AND revoked_at IS NULL", playerId);
  });
  return json({ revoked });
}

export const routes: Route[] = [
  { method: "POST", surface: "player", path: "/api/adapter/link/start", access: "public", handler: startMod },
  { method: "POST", surface: "player", path: "/api/adapter/link/poll", access: "public", handler: pollMod },
  { method: "POST", surface: "player", path: "/api/server/link/start", access: "server", handler: startServer },
  { method: "POST", surface: "player", path: "/api/server/link/poll", access: "server", handler: pollServer },
  { method: "GET", surface: "player", path: "/api/server/players/:subjectId", access: "server", handler: serverPlayer },
  { method: "POST", surface: "player", path: "/api/server/players/:subjectId/unlink", access: "server", handler: serverUnlink },
  { method: "POST", surface: "player", path: "/api/players/me/link-device", access: "signedIn", handler: confirm },
  { method: "POST", surface: "player", path: "/api/players/me/link-device/preview", access: "signedIn", handler: preview },
  { method: "GET", surface: "player", path: "/api/players/me/links", access: "signedIn", handler: links },
  { method: "DELETE", surface: "player", path: "/api/players/me/links/:serverId", access: "signedIn", handler: removeLink },
  { method: "POST", surface: "player", path: "/api/players/me/adapter-tokens/revoke", access: "signedIn", handler: revokeAll },
];
