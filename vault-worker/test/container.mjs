// Runs the tests against the self-hosted image instead of wrangler dev: the
// image's runtime and config, with the test bundle mounted over its own.
import { execFileSync } from "node:child_process";
import { copyFileSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";

/** The `docker run` arguments that serve the test vault at 127.0.0.1:port. */
export function containerArgs({ root, temp, image, name, port, vars }) {
  const bundle = join(temp, "bundle");
  execFileSync(join(root, "node_modules", ".bin", "wrangler"),
    ["deploy", "test-entry/selfhost.ts", "-c", "wrangler.test.jsonc", "--dry-run", "--outdir", bundle],
    { cwd: root, stdio: ["ignore", "ignore", "inherit"], env: { ...process.env, WRANGLER_SEND_METRICS: "false", CI: "true" } });
  copyFileSync(join(bundle, "selfhost.js"), join(temp, "entry.js"));

  // The shipped config, on the test port, with the fake Discord's address.
  const config = readFileSync(join(root, "selfhost", "config.capnp"), "utf8")
    .replace('"0.0.0.0:8080"', `"127.0.0.1:${port}"`)
    .replace("bindings = [", 'bindings = [\n    (name = "FAKE_DISCORD_URL", fromEnvironment = "FAKE_DISCORD_URL"),');
  writeFileSync(join(temp, "config.capnp"), config);

  // Without --rm, so that a test can kill the container and start it again.
  return [
    "run", "--init", "--name", name, "--network", "host",
    "-v", `${join(temp, "entry.js")}:/app/entry.js:ro`,
    "-v", `${join(temp, "config.capnp")}:/app/config.capnp:ro`,
    "-v", `${join(root, "test", "assets")}:/app/public:ro`,
    // Tests pose as separate clients, as from behind a proxy.
    ...Object.entries({ ...vars, CLIENT_ADDRESS_HEADER: "CF-Connecting-IP" }).flatMap(([k, v]) => ["-e", `${k}=${v}`]),
    image,
  ];
}
