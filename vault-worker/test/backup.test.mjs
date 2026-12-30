// Downloading the vault and restoring it (src/backupformat.ts).
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { DatabaseSync } from "node:sqlite";
import { before, test } from "node:test";
import { fileURLToPath } from "node:url";
import "../scripts/gen-schema.mjs";
import { api, balanceOf, itemRow, makeAdmin, makeItem, makePlayer, makeSession, one, sql } from "./harness.mjs";

const { migrations } = await import("../src/schema.gen.ts");

let admin;
before(async () => {
  admin = (await makeAdmin()).session;
});

// A restore signs everyone out, so each use takes a new administrator session.
const signInAgain = async () => (admin = (await makeAdmin()).session);
const send = (method, path, options = {}) => api(method, path, { admin: true, session: admin, ...options });
const restore = (backup, replace = true) => send("POST", `/admin/restore${replace ? "?replace=yes" : ""}`, { body: backup });
const download = async () => {
  const response = await send("GET", "/admin/backup");
  assert.equal(response.status, 200);
  return response;
};

test("backups are for administrators only", async () => {
  const player = await makePlayer();
  const session = await makeSession(player.id);
  for (const [method, path] of [["GET", "/admin/backup"], ["GET", "/admin/backup/status"], ["POST", "/admin/restore?replace=yes"]]) {
    assert.equal((await api(method, path, { admin: true })).status, 401);
    assert.equal((await api(method, path, { admin: true, session })).status, 403);
    assert.equal((await api(method, path, { admin: true, token: player.token })).status, 401);
  }
});

test("a backup holds the vault and no sign-ins", async () => {
  const player = await makePlayer({ balance: 70 });
  const item = await makeItem(player);
  await makeSession(player.id);
  const response = await download();
  assert.match(response.headers.get("content-disposition"), /^attachment; filename="vault-backup-.*\.json"$/);
  const backup = response.body;
  assert.equal(backup.schema, migrations.at(-1).version);
  const ids = backup.tables.canonical_items.rows.map((row) => row[backup.tables.canonical_items.columns.indexOf("id")]);
  assert.ok(ids.includes(item));
  for (const name of ["web_sessions", "device_links", "server_link_codes", "schema_migrations"]) {
    assert.equal(backup.tables[name], undefined, name);
  }
  assert.equal((await one("SELECT action FROM admin_log ORDER BY id DESC LIMIT 1")).action, "Downloaded a backup");
});

test("a restore brings back the items and coins of the backup", async () => {
  const player = await makePlayer({ balance: 70 });
  const item = await makeItem(player, { quantity: 3 });
  const backup = (await download()).body;

  await sql(["UPDATE wallets SET balance = 0 WHERE player_id = ?", player.id], ["DELETE FROM canonical_items WHERE id = ?", item]);
  const later = await makePlayer({ balance: 5 });

  const response = await restore(backup);
  assert.equal(response.status, 200, JSON.stringify(response.body));
  assert.deepEqual(response.body.totals, backup.totals);
  assert.equal(await balanceOf(player), 70);
  assert.equal((await itemRow(item)).quantity, 3);
  assert.equal(await one("SELECT id FROM players WHERE id = ?", later.id), undefined);
  // The mod's link survives, and dashboard sign-ins do not.
  assert.equal((await api("GET", "/api/players/me/wallet", { token: player.token })).status, 200);
  assert.equal((await send("GET", "/admin/backup/status")).status, 401);
  await signInAgain();
  assert.equal((await one("SELECT action FROM admin_log ORDER BY id DESC LIMIT 1")).action, "Restored a backup");
});

test("a vault with something in it is replaced only on request, and a bad file changes nothing", async () => {
  const player = await makePlayer({ balance: 12 });
  await makeItem(player);
  const backup = (await download()).body;
  await sql(["UPDATE wallets SET balance = 13 WHERE player_id = ?", player.id]);

  assert.equal((await restore(backup, false)).status, 409);
  for (const bad of [
    { format: "something else" },
    { ...backup, schema: 100_000 },
    { ...backup, tables: { ...backup.tables, unheard_of: { columns: [], rows: [] } } },
    { ...backup, tables: { ...backup.tables, wallets: { columns: ["player_id"], rows: [["nobody"]] } } },
    { ...backup, tables: { ...backup.tables, wallets: { columns: ["player_id", "nope"], rows: [] } } },
  ]) {
    const response = await restore(bad);
    assert.equal(response.status, 400, JSON.stringify(response.body));
    assert.equal(await balanceOf(player), 13);
  }
});

test("a copy of the database from Cloudflare converts to a file that restores, even from an older vault", async (t) => {
  const dir = mkdtempSync(join(tmpdir(), "vault-copy-"));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const current = (await download()).body;
  t.after(async () => {
    await signInAgain();
    assert.equal((await restore(current)).status, 200);
    await signInAgain();
  });

  // A database as it was before the last migration.
  const path = join(dir, "vault.sqlite");
  const file = new DatabaseSync(path);
  file.exec("CREATE TABLE schema_migrations (version INTEGER PRIMARY KEY)");
  for (const migration of migrations.slice(0, -1)) {
    file.exec(`BEGIN; ${migration.up}; INSERT INTO schema_migrations (version) VALUES (${migration.version}); COMMIT`);
  }
  file.exec(`INSERT INTO players (id, discord_id, username) VALUES ('old', 'd-old', 'old');
    INSERT INTO wallets (player_id, balance) VALUES ('old', 33)`);
  file.close();

  const out = join(dir, "backup.json");
  const root = fileURLToPath(new URL("..", import.meta.url));
  execFileSync(process.execPath, ["scripts/backup-from-sqlite.mjs", path, out], { cwd: root });
  const backup = JSON.parse(readFileSync(out, "utf8"));
  assert.equal(backup.schema, migrations.at(-2).version);

  const response = await restore(backup);
  assert.equal(response.status, 200, JSON.stringify(response.body));
  assert.equal(response.body.totals.coins, 33);
  assert.equal((await one("SELECT MAX(version) AS v FROM schema_migrations")).v, migrations.at(-1).version);
});

test("a restore takes a recent sign-in", async () => {
  await signInAgain();
  const backup = (await download()).body;
  const { id } = await makeAdmin();
  const session = await makeSession(id, { signedIn: "-1 hour" });
  const refused = await api("POST", "/admin/restore?replace=yes", { admin: true, session, body: backup });
  assert.deepEqual([refused.status, refused.body], [403, "sign in again first, then restore"]);
});
