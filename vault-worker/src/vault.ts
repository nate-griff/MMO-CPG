// The whole vault is one object: one writer, one transaction at a time.
import { DurableObject } from "cloudflare:workers";
import { signIn, signOut } from "./accounts";
import { authorize, isAllowed } from "./auth";
import { Db } from "./db";
import type { Profile, SignIn } from "./discord";
import type { Env, Surface } from "./env";
import { HttpError, plain } from "./http";
import { RateLimiter } from "./ratelimit";
import { match, type Ctx } from "./router";
import { routes } from "./routes";
import { migrations } from "./schema.gen";
import { hasSweepWork, onArm, sweep, sweepIntervalMs } from "./sweep";

class Rollback {}

const notFound = () => plain(404, "404 page not found");

export class VaultDO extends DurableObject<Env> {
  private readonly limiters = {
    linkStart: new RateLimiter(10_000, 5),
    serverLinkStart: new RateLimiter(10_000, 5),
    // A mod asks every few seconds while it waits, and several may share an address.
    linkPoll: new RateLimiter(500, 120),
    signIn: new RateLimiter(5_000, 20),
  };

  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    ctx.blockConcurrencyWhile(async () => {
      this.migrate();
      await this.arm();
    });
  }

  protected db(): Db {
    return new Db(this.ctx.storage.sql);
  }

  protected tx = <T>(work: () => T): T => this.ctx.storage.transactionSync(work);

  private dryRun = <T>(work: () => T): T => {
    let result: T | undefined;
    try {
      this.ctx.storage.transactionSync(() => {
        result = work();
        throw new Rollback();
      });
    } catch (error) {
      if (!(error instanceof Rollback)) throw error;
    }
    return result as T;
  };

  private migrate(): void {
    const sql = this.ctx.storage.sql;
    sql.exec("CREATE TABLE IF NOT EXISTS schema_migrations (version INTEGER PRIMARY KEY)");
    const applied = new Set(sql.exec<{ version: number }>("SELECT version FROM schema_migrations").toArray().map((r) => r.version));
    for (const migration of migrations) {
      if (applied.has(migration.version)) continue;
      this.tx(() => {
        sql.exec(migration.up);
        sql.exec("INSERT INTO schema_migrations (version) VALUES (?)", migration.version);
      });
    }
  }

  private async arm(): Promise<void> {
    if ((await this.ctx.storage.getAlarm()) !== null) return;
    if (!hasSweepWork(this.db())) return;
    this.tx(() => onArm(this.db(), Date.now()));
    await this.ctx.storage.setAlarm(Date.now() + sweepIntervalMs);
  }

  async alarm(): Promise<void> {
    const swept = sweep(this.db(), this.tx, Date.now());
    if (swept > 0) console.log(`abandon sweep: flipped ${swept} stale session(s) to Abandoned`);
    if (hasSweepWork(this.db())) await this.ctx.storage.setAlarm(Date.now() + sweepIntervalMs);
  }

  /** Whether this address may try another sign-in, which makes the vault call Discord. */
  allowSignIn(address: string): boolean {
    return this.limiters.signIn.allow(address);
  }

  /** The Discord callback, after Discord has said who this is. */
  signIn(profile: Profile, previousToken: string): SignIn {
    return this.tx(() => signIn(this.db(), this.env, profile, previousToken));
  }

  signOut(token: string): void {
    signOut(this.db(), token);
  }

  /** An API request the Worker passed on, or undefined if no route has this path. */
  async handle(request: Request, surface: Surface): Promise<Response | undefined> {
    const url = new URL(request.url);
    const found = match(routes, surface, request.method, url.pathname);
    const api = surface === "player" && (url.pathname === "/api" || url.pathname.startsWith("/api/"));
    if (!found && !api) return undefined;
    if (found && "wrongMethod" in found) return new Response(null, { status: 405 });
    try {
      const db = this.db();
      if (!found) {
        // Only a caller the vault knows learns that a route is missing.
        authorize(db, this.env, request, { method: "GET", surface, path: url.pathname, access: "player", handler: () => notFound() });
        return notFound();
      }
      const who = authorize(db, this.env, request, found.route);
      const context: Ctx = {
        request,
        url,
        env: this.env,
        db,
        tx: this.tx,
        dryRun: this.dryRun,
        params: found.params,
        ...who,
        isAllowed: (playerId) => isAllowed(db, this.env, playerId),
        limiters: this.limiters,
      };
      const response = await found.route.handler(context);
      if (request.method !== "GET") await this.arm();
      return response;
    } catch (error) {
      if (error instanceof HttpError) return error.response();
      console.error(`${request.method} ${url.pathname}: ${error instanceof Error ? error.stack : error}`);
      return plain(500, "internal error");
    }
  }
}
