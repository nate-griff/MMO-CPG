import type { Db } from "./db";
import { HttpError } from "./http";

export interface Caller {
  playerId: string;
  kind: "client" | "server";
  gameId: string;
  serverId?: string;
}

const playerHeader = "X-Vault-Player";
const idle = "datetime('now', '-90 days')";

export async function sha256Hex(value: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  return Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, "0")).join("");
}

/**
 * The bearer token and game-server paths of the Go vault's
 * RequireAdapterTokenOrSession. Dashboard cookie sessions are not ported.
 * The only await is the hash, before anything is read.
 */
export async function authenticate(request: Request, db: () => Db): Promise<Caller> {
  const header = request.headers.get("Authorization") ?? "";
  const unauthorized = new HttpError(401, "unauthorized");

  if (header.startsWith("Server ")) {
    const secret = header.slice("Server ".length);
    if (!secret) throw unauthorized;
    const hash = await sha256Hex(secret);
    const q = db();
    const server = q.first<{ id: string; game_id: string }>(
      "SELECT id, game_id FROM game_servers WHERE secret_hash = ? AND revoked_at IS NULL",
      hash,
    );
    if (!server) throw unauthorized;
    q.run("UPDATE game_servers SET last_used_at = CURRENT_TIMESTAMP WHERE id = ?", server.id);
    const playerId = request.headers.get(playerHeader);
    if (!playerId) throw new HttpError(403, `missing ${playerHeader} header`);
    const grant = q.first<{ player_id: string }>(
      `SELECT player_id FROM server_grants WHERE server_id = ? AND player_id = ? AND revoked_at IS NULL
       AND COALESCE(last_used_at, created_at) > ${idle}`,
      server.id,
      playerId,
    );
    if (!grant) throw new HttpError(403, "this player has not approved this server");
    q.run(
      "UPDATE server_grants SET last_used_at = CURRENT_TIMESTAMP WHERE server_id = ? AND player_id = ? AND revoked_at IS NULL",
      server.id,
      grant.player_id,
    );
    return { playerId: grant.player_id, kind: "server", gameId: server.game_id, serverId: server.id };
  }

  if (!header.startsWith("Bearer ") || header.length === "Bearer ".length) throw unauthorized;
  const hash = await sha256Hex(header.slice("Bearer ".length));
  const q = db();
  const token = q.first<{ player_id: string; game_id: string }>(
    `SELECT player_id, game_id FROM adapter_tokens WHERE token_hash = ? AND revoked_at IS NULL
     AND COALESCE(last_used_at, created_at) > ${idle}`,
    hash,
  );
  if (!token) throw unauthorized;
  q.run("UPDATE adapter_tokens SET last_used_at = CURRENT_TIMESTAMP WHERE token_hash = ?", hash);
  return { playerId: token.player_id, kind: "client", gameId: token.game_id };
}

export function allowGame(caller: Caller, gameId: string): void {
  if (caller.gameId !== "" && caller.gameId === gameId) return;
  throw new HttpError(403, "this link is for another game");
}
