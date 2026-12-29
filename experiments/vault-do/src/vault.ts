import { DurableObject } from "cloudflare:workers";
import { allowGame, authenticate, type Caller } from "./auth";
import * as checkout from "./checkout";
import { Db, type Meter } from "./db";
import { HttpError, empty, field, isString, json, plain, readObject } from "./http";
import { migrations } from "./schema.gen";
import { sweep } from "./sweep";

export interface Env {
  VAULT: DurableObjectNamespace<VaultDO>;
  TRIAL_KEY?: string;
  TEST_HOOKS?: string;
}

const sweepIntervalMs = 60_000;

/** One object holds the whole vault, as one SQLite file does for the Go vault. */
export class VaultDO extends DurableObject<Env> {
  private startedAt = Date.now();

  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    ctx.blockConcurrencyWhile(async () => {
      this.migrate();
      await this.armIfNeeded();
    });
  }

  private db(meter: Meter = { rowsRead: 0, rowsWritten: 0 }): Db {
    return new Db(this.ctx.storage.sql, meter);
  }

  private transaction = <T>(work: () => T): T => this.ctx.storage.transactionSync(work);

  private migrate(): void {
    const sql = this.ctx.storage.sql;
    sql.exec("CREATE TABLE IF NOT EXISTS schema_migrations (version INTEGER PRIMARY KEY)");
    const applied = new Set(sql.exec<{ version: number }>("SELECT version FROM schema_migrations").toArray().map((r) => r.version));
    for (const migration of migrations) {
      if (applied.has(migration.version)) continue;
      this.transaction(() => {
        sql.exec(migration.up);
        sql.exec("INSERT INTO schema_migrations (version) VALUES (?)", migration.version);
      });
    }
  }

  private hasActiveSession(): boolean {
    return this.db().first("SELECT 1 AS one FROM checkout_sessions WHERE status = 'Active' LIMIT 1") !== undefined;
  }

  private async armIfNeeded(): Promise<void> {
    if ((await this.ctx.storage.getAlarm()) === null && this.hasActiveSession()) {
      await this.ctx.storage.setAlarm(Date.now() + sweepIntervalMs);
    }
  }

  async alarm(): Promise<void> {
    const swept = sweep(this.db(), this.transaction, Date.now(), this.startedAt);
    if (swept > 0) console.log(`abandon sweep: flipped ${swept} stale session(s) to Abandoned`);
    // With nothing checked out there is nothing to sweep, so the object can sleep.
    if (this.hasActiveSession()) await this.ctx.storage.setAlarm(Date.now() + sweepIntervalMs);
  }

  async fetch(request: Request): Promise<Response> {
    const meter: Meter = { rowsRead: 0, rowsWritten: 0 };
    let response: Response;
    try {
      response = await this.route(request, meter);
    } catch (error) {
      if (error instanceof HttpError) {
        response = error.response();
      } else {
        console.error(`${request.method} ${new URL(request.url).pathname}: ${error}`);
        response = plain(500, "internal error");
      }
    }
    response.headers.set("X-Request-Keys", "1");
    if (this.env.TEST_HOOKS === "1") {
      response.headers.set("X-Rows-Read", String(meter.rowsRead));
      response.headers.set("X-Rows-Written", String(meter.rowsWritten));
    }
    return response;
  }

  private async route(request: Request, meter: Meter): Promise<Response> {
    const url = new URL(request.url);
    const path = url.pathname;
    const method = request.method;

    if (path.startsWith("/__test/")) return this.testHook(path, request);

    let handler: ((caller: Caller, db: Db) => Response | Promise<Response>) | undefined;
    let match: RegExpMatchArray | null;
    if (method === "GET" && path === "/api/players/me/items") {
      handler = (c, db) => json(checkout.myItems(db, c));
    } else if (method === "GET" && path === "/api/players/me/sessions/active") {
      handler = (c, db) => json(checkout.active(db, c, url.searchParams.get("gameId") ?? ""));
    } else if (method === "POST" && (match = path.match(/^\/api\/games\/([^/]+)\/eligibility$/))) {
      const gameId = decodeURIComponent(match[1]!);
      handler = (c, db) => json(checkout.eligibility(db, c, gameId));
    } else if (method === "POST" && path === "/api/sessions") {
      handler = async (c, db) => {
        const { gameId, itemIds } = checkout.decodeCreate(await readObject(request));
        allowGame(c, gameId);
        if (new Set(itemIds).size !== itemIds.length) throw new HttpError(400, "duplicate item ids in request");
        // Awaited before the transaction, so that the alarm and the session are
        // written in one atomic step.
        const unarmed = (await this.ctx.storage.getAlarm()) === null;
        const session = this.transaction(() => checkout.create(db, c, gameId, itemIds));
        if (unarmed) {
          void this.ctx.storage.setAlarm(Date.now() + sweepIntervalMs);
          db.meter.rowsWritten += 1;
        }
        return json(session);
      };
    } else if ((match = path.match(/^\/api\/sessions\/([^/]+)(\/claim|\/heartbeat|\/reconcile)?$/))) {
      const sessionId = decodeURIComponent(match[1]!);
      const action = match[2] ?? "";
      if (method === "GET" && action === "") {
        handler = (c, db) => json(checkout.get(db, c, sessionId));
      } else if (method === "POST" && action === "/claim") {
        handler = async (c, db) => {
          const claimId = field(await readObject(request), "claimId", isString) ?? "";
          if (!claimId || [...claimId].length > 64) throw new HttpError(400, "invalid request body");
          return json(this.transaction(() => checkout.claim(db, c, sessionId, claimId)));
        };
      } else if (method === "POST" && (action === "/heartbeat" || action === "/reconcile")) {
        const apply = action === "/heartbeat" ? checkout.heartbeat : checkout.reconcile;
        handler = async (c, db) => {
          const report = checkout.decodeReport(await readObject(request));
          this.transaction(() => apply(db, c, sessionId, report));
          return empty();
        };
      }
    }
    if (!handler) return plain(404, "404 page not found");

    const caller = await authenticate(request, () => this.db(meter));
    return handler(caller, this.db(meter));
  }

  /** Seeding and inspection for the trial's tests. Off unless TEST_HOOKS is "1". */
  private async testHook(path: string, request: Request): Promise<Response> {
    if (this.env.TEST_HOOKS !== "1") return plain(404, "404 page not found");
    if (path === "/__test/sql") {
      const { statements } = (await request.json()) as { statements: [string, ...unknown[]][] };
      const results = this.transaction(() => {
        const db = this.db();
        return statements.map(([query, ...params]) => db.all(query, ...params));
      });
      return json({ results });
    }
    if (path === "/__test/alarm") {
      return json({ alarm: await this.ctx.storage.getAlarm() });
    }
    return plain(404, "404 page not found");
  }
}
