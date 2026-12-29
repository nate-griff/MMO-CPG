// Self-hosted workerd only. It starts and kills its own workerd, on a fresh ./data.
//   1. kill -9 during heavy traffic, restart, check that nothing duplicated or vanished;
//   2. kill -9 with a sweep alarm pending, restart, send nothing, and see it fire.
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { readdirSync, rmSync, mkdirSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import * as h from "./harness.mjs";
import { checkInvariants } from "./invariants.mjs";

const root = new URL("..", import.meta.url).pathname;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let server;

async function start() {
  server = spawn(`${root}node_modules/.bin/workerd`, ["serve", "workerd.capnp"], {
    cwd: root,
    env: { ...process.env, TRIAL_KEY: process.env.TRIAL_KEY ?? "k", TEST_HOOKS: "1" },
    stdio: "ignore",
    detached: true,
  });
  for (let i = 0; i < 100; i++) {
    await sleep(100);
    try {
      // Refused by the key check, so it never reaches the object.
      await fetch(h.base + "/healthz", { headers: { "X-Trial-Key": "not-the-key" } });
      return;
    } catch {}
  }
  throw new Error("workerd did not start");
}

async function kill() {
  const exited = new Promise((r) => server.once("exit", r));
  process.kill(-server.pid, "SIGKILL");
  await exited;
}

rmSync(`${root}data`, { recursive: true, force: true });
mkdirSync(`${root}data`);
await start();
try {
  const players = [];
  const initial = new Map();
  for (let p = 0; p < 16; p++) {
    const player = await h.makePlayer();
    player.items = [];
    for (let i = 0; i < 4; i++) {
      const id = await h.makeItem(player, { quantity: 20 });
      player.items.push(id);
      initial.set(id, 20);
    }
    players.push(player);
  }

  let acknowledged = 0;
  for (let round = 0; round < 8; round++) {
    const closed = [];
    let stop = false;
    const traffic = players.map(async (player) => {
      let id;
      while (!stop) {
        try {
          if (!id) {
            const res = await h.checkout(player, player.items);
            id = res.status === 200 ? res.body.id : res.body.id;
          } else {
            const s = { id, player };
            await h.post(s, "heartbeat", { items: [{ itemId: player.items[0], quantity: 20 - round }] });
            const res = await h.post(s, "reconcile", { items: [] });
            if (res.status === 200) {
              closed.push(id);
              id = undefined;
            }
          }
        } catch {
          return; // the server was killed under us
        }
      }
    });
    await sleep(150 + Math.floor(Math.random() * 400));
    await kill();
    stop = true;
    await Promise.all(traffic);
    await start();
    await checkInvariants(players, initial);
    // Every reconcile that was answered 200 must have survived the kill.
    for (const id of closed) assert.equal((await h.sessionRow(id)).status, "Reconciled", "an acknowledged write was lost");
    acknowledged += closed.length;
  }
  console.log(`ok: 8 hard kills under load, ${acknowledged} acknowledged reconciles all kept, no item duplicated or lost`);

  const s = await h.session(1);
  await h.post(s, "heartbeat", { items: [] });
  await h.sql(["UPDATE checkout_sessions SET last_heartbeat_at = datetime('now', '-10 minutes') WHERE id = ?", s.id]);
  await kill();
  await start();
  console.log("waiting 75s after a restart, sending nothing");
  await sleep(75_000);
  const dir = `${root}data/mmo-cpg-vault-trial/`;
  let status;
  for (const name of readdirSync(dir).filter((n) => n.endsWith(".sqlite") && n !== "metadata.sqlite")) {
    const db = new DatabaseSync(dir + name, { readOnly: true });
    status = db.prepare("SELECT status FROM checkout_sessions WHERE id = ?").get(s.id)?.status ?? status;
    db.close();
  }
  assert.equal(status, "Abandoned", "the alarm did not fire after the restart");
  console.log("ok: the pending sweep alarm survived the restart and fired with no traffic");
} finally {
  if (server.exitCode === null && server.signalCode === null) await kill();
}
