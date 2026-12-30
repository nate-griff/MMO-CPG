// Starts a vault, runs the black-box tests against it and stops it.
//
//   node test/run.mjs [test files...]
//
// PORT_BASE (default 8700) picks the vault's port, so two runs can share a machine.
// The fake Discord and the inspector take any free port: a fixed one can be in use,
// which stops the start.
// --serve starts the vault at http://127.0.0.1:PORT_BASE and waits, printing the
// environment to use. The adapters' tests run against it.
// VAULT_IMAGE=<image> runs the self-hosted container instead of wrangler dev.
import { spawn, spawnSync } from "node:child_process";
import { mkdtempSync, readdirSync, rmSync } from "node:fs";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { containerArgs } from "./container.mjs";

const root = fileURLToPath(new URL("..", import.meta.url));
const args = process.argv.slice(2);
const serve = args.includes("--serve");
const files = args.filter((a) => !a.startsWith("--"));
const base = Number(process.env.PORT_BASE ?? 8700);
const temp = mkdtempSync(join(tmpdir(), "vault-test-"));
const children = [];
const image = process.env.VAULT_IMAGE;
const container = `vault-test-${base}`;

// A stand-in for Discord: the code a test sends to the callback is the Discord ID,
// but "no-id" gets an answer without one and "never-answer" gets none.
const discord = createServer(async (req, res) => {
  let body = "";
  for await (const chunk of req) body += chunk;
  const send = (status, value) => {
    res.writeHead(status, { "Content-Type": "application/json" });
    res.end(JSON.stringify(value));
  };
  if (req.url === "/token") {
    const code = new URLSearchParams(body).get("code");
    if (code === "never-answer") return;
    return code ? send(200, { access_token: code, token_type: "Bearer" }) : send(400, { error: "invalid_grant" });
  }
  if (req.url === "/user") {
    const id = (req.headers.authorization ?? "").replace("Bearer ", "");
    if (id === "no-id") return send(200, {});
    return send(200, { id, username: `user-${id}`, avatar: null });
  }
  send(404, {});
});
await new Promise((resolve) => discord.listen(0, "127.0.0.1", resolve));

const env = { ...process.env, FAKE_DISCORD_URL: `http://127.0.0.1:${discord.address().port}` };

function start(command, commandArgs, options) {
  const child = spawn(command, commandArgs, { stdio: ["ignore", "pipe", "pipe"], detached: true, ...options });
  let log = "";
  child.stdout.on("data", (d) => (log += d));
  child.stderr.on("data", (d) => (log += d));
  child.log = () => log;
  children.push(child);
  return child;
}

function stop() {
  for (const child of children) {
    try {
      process.kill(-child.pid, "SIGTERM");
    } catch {}
  }
  if (image) spawnSync("docker", ["rm", "--force", "--volumes", container], { stdio: "ignore" });
  discord.close();
  rmSync(temp, { recursive: true, force: true });
}

async function ready(url, child) {
  for (let i = 0; i < 600; i++) {
    if (child.exitCode !== null) break;
    try {
      if ((await fetch(url)).ok) return;
    } catch {}
    await new Promise((r) => setTimeout(r, 200));
  }
  console.error(child.log());
  stop();
  process.exit(1);
}

// Two host names on one port. The adapters are given an address by number.
env.BASE_URL = `http://${serve ? "127.0.0.1" : "localhost"}:${base}`;
env.ADMIN_BASE_URL = `http://${serve ? "localhost" : "127.0.0.1"}:${base}`;
const vars = {
  BASE_URL: env.BASE_URL,
  ADMIN_BASE_URL: env.ADMIN_BASE_URL,
  DISCORD_CLIENT_ID: "test",
  DISCORD_CLIENT_SECRET: "test",
  ADMIN_DISCORD_IDS: "test-admin",
  ADMIN_PLAYER_IDS: "test-passkey-admin,test-late-admin",
  FAKE_DISCORD_URL: env.FAKE_DISCORD_URL,
};
if (image) {
  env.VAULT_CONTAINER = container;
  spawnSync("docker", ["rm", "--force", "--volumes", container], { stdio: "ignore" });
}
const server = image
  ? start("docker", containerArgs({ root, temp, image, name: container, port: base, vars }), { cwd: root })
  : start(
      join(root, "node_modules", ".bin", "wrangler"),
      [
        "dev", "-c", "wrangler.test.jsonc", "--ip", "127.0.0.1", "--port", String(base),
        "--inspector-port", "0", "--persist-to", join(temp, "state"),
        "--show-interactive-dev-session=false",
        ...Object.entries(vars).flatMap(([k, v]) => ["--var", `${k}:${v}`]),
      ],
      { cwd: root, env: { ...env, WRANGLER_SEND_METRICS: "false", CI: "true" } },
    );
await ready(`${env.BASE_URL}/healthz`, server);

if (serve) {
  server.stdout.pipe(process.stdout);
  server.stderr.pipe(process.stderr);
  for (const key of ["BASE_URL", "ADMIN_BASE_URL", "FAKE_DISCORD_URL"]) {
    if (env[key]) console.log(`export ${key}=${env[key]}`);
  }
  process.on("SIGINT", () => (stop(), process.exit(0)));
  process.on("SIGTERM", () => (stop(), process.exit(0)));
} else {
  const chosen = files.length > 0 ? files : readdirSync(join(root, "test")).filter((f) => f.endsWith(".test.mjs")).map((f) => `test/${f}`);
  // Not spawnSync: the fake Discord lives in this process.
  const tests = spawn(process.execPath, ["--test", "--test-concurrency=1", ...chosen], { cwd: root, env, stdio: "inherit" });
  const code = await new Promise((resolve) => tests.on("close", resolve));
  if (code !== 0) console.error(server.log().split("\n").slice(-60).join("\n"));
  stop();
  process.exit(code ?? 1);
}
