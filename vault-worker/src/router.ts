import type { Caller } from "./auth";
import type { Database } from "./backupformat";
import type { Db } from "./db";
import type { Env, Surface } from "./env";
import type { RateLimiter } from "./ratelimit";

/**
 * Who may call a route.
 *  public   anyone
 *  server   a game server, by its secret
 *  signedIn a dashboard session
 *  player   a dashboard session, a game server acting for a player, or a mod token
 *  admin    a dashboard session of an account in ADMIN_DISCORD_IDS or ADMIN_PLAYER_IDS
 */
export type Access = "public" | "server" | "signedIn" | "player" | "admin";

export interface Ctx {
  request: Request;
  url: URL;
  env: Env;
  /** Which of the two sites was asked. */
  surface: Surface;
  db: Db;
  /** The same storage, table by table, for backups. */
  storage: Database;
  /** One SQLite transaction. Only a throw rolls it back; a return commits. No await inside. */
  tx<T>(work: () => T): T;
  /** Runs work in a transaction that is always rolled back, and returns its result. */
  dryRun<T>(work: () => T): T;
  /** Path parameters, already decoded. */
  params: Record<string, string>;
  /** Set for signedIn, player and admin routes. */
  caller?: Caller;
  /** Set for server routes. */
  serverId?: string;
  /** Whether this player is an administrator or on the allowlist. */
  isAllowed(playerId: string): boolean;
  limiters: {
    linkStart: RateLimiter;
    serverLinkStart: RateLimiter;
    linkPoll: RateLimiter;
    signIn: RateLimiter;
    signUp: RateLimiter;
  };
}

export interface Route {
  method: "GET" | "POST" | "PUT" | "DELETE";
  surface: Surface;
  /** Such as /api/sessions/:id/claim */
  path: string;
  access: Access;
  /** A player removed from the allowlist may still call it, to return what they hold. */
  allowRemoved?: boolean;
  handler(ctx: Ctx): Response | Promise<Response>;
}

export type Match = { route: Route; params: Record<string, string> } | { wrongMethod: true } | undefined;

export function match(routes: Route[], surface: Surface, method: string, pathname: string): Match {
  const parts = pathname.split("/");
  let wrongMethod = false;
  for (const route of routes) {
    if (route.surface !== surface) continue;
    const pattern = route.path.split("/");
    if (pattern.length !== parts.length) continue;
    const params: Record<string, string> = {};
    const same = pattern.every((segment, i) => {
      if (!segment.startsWith(":")) return segment === parts[i];
      if (!parts[i]) return false;
      try {
        params[segment.slice(1)] = decodeURIComponent(parts[i]!);
      } catch {
        return false;
      }
      return true;
    });
    if (!same) continue;
    if (route.method === method) return { route, params };
    wrongMethod = true;
  }
  return wrongMethod ? { wrongMethod: true } : undefined;
}
