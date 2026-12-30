// Who is calling. Everything here is synchronous.
import type { Db } from "./db";
import { isAdmin, type Env } from "./env";
import { sha256Hex } from "./hash";
import { HttpError } from "./http";
import type { PlayerRow } from "./model";
import type { Route } from "./router";
import { sqlTime } from "./time";

export type CallerKind = "dashboard" | "client" | "server";

export interface Caller {
  playerId: string;
  kind: CallerKind;
  /** The game a mod token or server is for. Empty for the dashboard. */
  gameId: string;
  serverId?: string;
}

export const vouchedByVault = "vault";
export const vouchedByClient = "client";

export function vouchedBy(caller: Caller): string {
  return caller.kind === "server" ? `server:${caller.serverId}` : vouchedByClient;
}

const rank = (v: string) => (v === vouchedByVault ? 2 : v.startsWith("server:") ? 1 : 0);
export const leastTrusted = (a: string, b: string) => (rank(b) < rank(a) ? b : a);

/** A dashboard session may act for any game; a mod token or server only for its own. */
export function allowGame(caller: Caller, gameId: string): void {
  if (caller.kind === "dashboard" || (caller.gameId !== "" && caller.gameId === gameId)) return;
  throw new HttpError(403, "this link is for another game");
}

export const isSuspended = (db: Db, playerId: string) =>
  db.first("SELECT 1 AS one FROM suspensions WHERE player_id = ?", playerId) !== undefined;

/** An administrator, or an approved account that is not suspended. */
export function isAllowed(db: Db, env: Env, playerId: string): boolean {
  const player = db.first<PlayerRow>("SELECT * FROM players WHERE id = ?", playerId);
  if (!player) return false;
  if (isAdmin(env, player)) return true;
  if (isSuspended(db, playerId)) return false;
  return (
    player.allowed_at !== null ||
    (player.discord_id !== null &&
      db.first("SELECT 1 AS one FROM allowed_players WHERE discord_id = ?", player.discord_id) !== undefined)
  );
}

export function cookie(request: Request, name: string): string {
  for (const part of (request.headers.get("Cookie") ?? "").split(";")) {
    const at = part.indexOf("=");
    if (at > 0 && part.slice(0, at).trim() === name) return part.slice(at + 1).trim();
  }
  return "";
}

export function sessionPlayer(db: Db, token: string): string | undefined {
  if (!token) return undefined;
  return db.first<{ player_id: string }>(
    "SELECT player_id FROM web_sessions WHERE token_hash = ? AND expires_at > ?",
    sha256Hex(token),
    sqlTime(),
  )?.player_id;
}

const recentMs = 10 * 60_000;

/** Whether the person behind this session signed in within the last few minutes. */
export const signedInRecently = (db: Db, token: string) =>
  db.first(
    "SELECT 1 AS one FROM web_sessions WHERE token_hash = ? AND signed_in_at > ?",
    sha256Hex(token),
    sqlTime(Date.now() - recentMs),
  ) !== undefined;

/** For changes to how an account signs in: an old or borrowed session is not enough. */
export function requireRecentSignIn(db: Db, token: string): void {
  if (!signedInRecently(db, token)) throw new HttpError(403, "sign in again first, then change how you sign in");
}

const unauthorized = () => new HttpError(401, "unauthorized");
const notAllowed = () => new HttpError(403, "this account is not allowed to use this vault");
const idle = "datetime('now', '-90 days')";

function requireServer(db: Db, request: Request): { id: string; game_id: string } {
  const header = request.headers.get("Authorization") ?? "";
  const secret = header.startsWith("Server ") ? header.slice("Server ".length) : "";
  if (!secret) throw unauthorized();
  const server = db.first<{ id: string; game_id: string }>(
    "SELECT id, game_id FROM game_servers WHERE secret_hash = ? AND revoked_at IS NULL",
    sha256Hex(secret),
  );
  if (!server) throw unauthorized();
  db.run("UPDATE game_servers SET last_used_at = CURRENT_TIMESTAMP WHERE id = ?", server.id);
  return server;
}

function playerCaller(db: Db, request: Request): Caller {
  const sessionId = sessionPlayer(db, cookie(request, "session"));
  if (sessionId) return { playerId: sessionId, kind: "dashboard", gameId: "" };

  const header = request.headers.get("Authorization") ?? "";
  if (header.startsWith("Server ")) {
    const server = requireServer(db, request);
    const playerId = request.headers.get("X-Vault-Player");
    if (!playerId) throw new HttpError(403, "missing X-Vault-Player header");
    const grant = db.first<{ player_id: string }>(
      `SELECT player_id FROM server_grants WHERE server_id = ? AND player_id = ? AND revoked_at IS NULL
       AND COALESCE(last_used_at, created_at) > ${idle}`,
      server.id,
      playerId,
    );
    if (!grant) throw new HttpError(403, "this player has not approved this server");
    db.run(
      "UPDATE server_grants SET last_used_at = CURRENT_TIMESTAMP WHERE server_id = ? AND player_id = ? AND revoked_at IS NULL",
      server.id,
      grant.player_id,
    );
    return { playerId: grant.player_id, kind: "server", gameId: server.game_id, serverId: server.id };
  }

  if (!header.startsWith("Bearer ") || header.length === "Bearer ".length) throw unauthorized();
  const hash = sha256Hex(header.slice("Bearer ".length));
  const token = db.first<{ player_id: string; game_id: string }>(
    `SELECT player_id, game_id FROM adapter_tokens WHERE token_hash = ? AND revoked_at IS NULL
     AND COALESCE(last_used_at, created_at) > ${idle}`,
    hash,
  );
  if (!token) throw unauthorized();
  db.run("UPDATE adapter_tokens SET last_used_at = CURRENT_TIMESTAMP WHERE token_hash = ?", hash);
  return { playerId: token.player_id, kind: "client", gameId: token.game_id };
}

export function authorize(db: Db, env: Env, request: Request, route: Route): { caller?: Caller; serverId?: string } {
  switch (route.access) {
    case "public":
      return {};
    case "server":
      return { serverId: requireServer(db, request).id };
    case "signedIn":
    case "admin": {
      const playerId = sessionPlayer(db, cookie(request, "session"));
      if (!playerId) throw unauthorized();
      const caller: Caller = { playerId, kind: "dashboard", gameId: "" };
      if (route.access === "admin") {
        const player = db.first<PlayerRow>("SELECT * FROM players WHERE id = ?", playerId);
        if (!player || !isAdmin(env, player)) throw new HttpError(403, "forbidden");
      } else if (!route.allowRemoved && !isAllowed(db, env, playerId)) {
        throw unauthorized();
      }
      return { caller };
    }
    case "player": {
      const caller = playerCaller(db, request);
      if (!route.allowRemoved && !isAllowed(db, env, caller.playerId)) {
        throw caller.kind === "dashboard" ? unauthorized() : notAllowed();
      }
      return { caller };
    }
  }
}
