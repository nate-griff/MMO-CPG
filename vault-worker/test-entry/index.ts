// TESTS ONLY. Adds routes that run any SQL, and points sign-in at a fake
// Discord. wrangler.jsonc never builds this file.
import { migrate } from "../src/backupformat";
import { database } from "../src/db";
import type { Env } from "../src/env";
import { migrations } from "../src/schema.gen";
import { VaultDO } from "../src/vault";
import { makeWorker } from "../src/worker";

export class TestVaultDO extends VaultDO {
  testSql(statements: [string, ...unknown[]][]): unknown[][] {
    return this.tx(() => {
      const db = this.db();
      return statements.map(([query, ...params]) => db.all(query, ...params));
    });
  }

  /** Empties this object, brings it to migration `from`, runs `seed`, then applies the rest. */
  async testUpgrade(from: number, seed: [string, ...unknown[]][], queries: [string, ...unknown[]][]): Promise<unknown[][]> {
    await this.ctx.storage.deleteAll();
    const run = (upTo: number) => migrate(database(this.ctx.storage.sql), migrations, upTo, this.tx);
    run(from);
    this.testSql(seed);
    run(Infinity);
    return this.testSql(queries);
  }

  async testAlarm(): Promise<void> {
    await this.alarm();
  }
}

type TestEnv = Env & { FAKE_DISCORD_URL: string };

const worker = makeWorker((env) => {
  const fake = (env as TestEnv).FAKE_DISCORD_URL;
  return { authorize: `${fake}/authorize`, token: `${fake}/token`, user: `${fake}/user` };
});

export default {
  async fetch(request: Request, env: TestEnv): Promise<Response> {
    const path = new URL(request.url).pathname;
    if (path.startsWith("/__test/")) {
      const vaults = env.VAULT as unknown as DurableObjectNamespace<TestVaultDO>;
      const stub = vaults.get(vaults.idFromName("vault"));
      if (path === "/__test/sql") {
        const { statements } = (await request.json()) as { statements: [string, ...unknown[]][] };
        try {
          return Response.json({ results: await stub.testSql(statements) });
        } catch (error) {
          return new Response(String(error), { status: 500 });
        }
      }
      if (path === "/__test/upgrade") {
        const { from, seed, queries } = (await request.json()) as {
          from: number;
          seed: [string, ...unknown[]][];
          queries: [string, ...unknown[]][];
        };
        // An object of its own, so that the vault under test is left alone.
        const spare = vaults.get(vaults.idFromName("upgrade"));
        try {
          return Response.json({ results: await spare.testUpgrade(from, seed, queries) });
        } catch (error) {
          return new Response(String(error), { status: 500 });
        }
      }
      if (path === "/__test/alarm") {
        await stub.testAlarm();
        return new Response("ok");
      }
      return new Response("unknown test route", { status: 404 });
    }
    return worker.fetch(request, env);
  },
};
