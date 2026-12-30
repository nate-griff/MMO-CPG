// What self-hosting (../selfhost) has to keep in step, and, when the tests run
// against the image (VAULT_IMAGE), that a vault survives being killed.
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import * as c from "./checkout-helpers.mjs";
import * as h from "./harness.mjs";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");

test("the self-hosted config has every setting and the runtime options of wrangler.jsonc", () => {
  const config = read("selfhost/config.capnp");
  const env = read("src/env.ts").match(/interface Env \{([\s\S]*?)\n\}/)[1];
  const settings = [...env.matchAll(/^ {2}(\w+)\??:/gm)].map((m) => m[1]).filter((n) => n !== "ASSETS" && n !== "VAULT");
  assert.ok(settings.includes("BASE_URL"), "could not read src/env.ts");
  for (const name of settings) {
    assert.ok(config.includes(`(name = "${name}", fromEnvironment = "${name}")`), `selfhost/config.capnp lacks ${name}`);
  }
  const wrangler = JSON.parse(read("wrangler.jsonc").replace(/^\s*\/\/.*$/gm, ""));
  assert.ok(config.includes(`compatibilityDate = "${wrangler.compatibility_date}"`), "compatibility dates differ");
  // Any other flag has to be added to config.capnp too.
  for (const flag of wrangler.compatibility_flags.filter((f) => f !== "nodejs_compat")) {
    assert.ok(config.includes(`"${flag}"`), `selfhost/config.capnp lacks the ${flag} flag`);
  }
});

const container = process.env.VAULT_CONTAINER;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function killAndStart() {
  execFileSync("docker", ["kill", "--signal", "KILL", container], { stdio: "ignore" });
  execFileSync("docker", ["start", container], { stdio: "ignore" });
  for (let i = 0; i < 100; i++) {
    try {
      if ((await fetch(h.base + "/healthz")).ok) return;
    } catch {}
    await sleep(100);
  }
  throw new Error("the vault did not start again");
}

test("data and a pending sweep survive a hard kill", { skip: !container && "needs VAULT_IMAGE", timeout: 150_000 }, async () => {
  const s = await c.session(1);
  assert.equal((await c.post(s, "heartbeat", {})).status, 200);
  await c.age(s, "last_heartbeat_at", 10);
  await killAndStart();
  // Nothing is sent meanwhile, so only the alarm saved on disk can sweep.
  await sleep(75_000);
  assert.equal((await c.sessionRow(s.id)).status, "Abandoned");
  assert.deepEqual(await c.states(...s.items), ["Locked"]);
});
