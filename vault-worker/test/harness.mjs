// Shared helpers for the black-box tests. The same tests run against the Go
// vault (TARGET=go) and the Worker (TARGET=worker); test/run.mjs sets these up.
import { execFileSync } from "node:child_process";
import { createHash, randomBytes, randomUUID } from "node:crypto";

export const target = process.env.TARGET ?? "worker";
export const isGo = target === "go";
export const base = process.env.BASE_URL;
export const adminBase = process.env.ADMIN_BASE_URL;
export const adminDiscordId = "test-admin";

const hash = (value) => createHash("sha256").update(value).digest("hex");

let sqlite;
async function goDatabase() {
  if (!sqlite) {
    const { DatabaseSync } = await import("node:sqlite");
    sqlite = new DatabaseSync(process.env.DB_PATH);
    sqlite.exec("PRAGMA busy_timeout = 10000; PRAGMA foreign_keys = ON");
  }
  return sqlite;
}

/** Runs [query, ...params] statements in one transaction and returns their rows. */
export async function sql(...statements) {
  if (isGo) {
    const db = await goDatabase();
    db.exec("BEGIN IMMEDIATE");
    try {
      const results = statements.map(([query, ...params]) => db.prepare(query).all(...params));
      db.exec("COMMIT");
      return results.map((rows) => rows.map((row) => ({ ...row })));
    } catch (error) {
      db.exec("ROLLBACK");
      throw error;
    }
  }
  const response = await fetch(base + "/__test/sql", { method: "POST", body: JSON.stringify({ statements }) });
  if (!response.ok) throw new Error(`seed failed: ${response.status} ${await response.text()}`);
  return (await response.json()).results;
}

export const one = async (query, ...params) => (await sql([query, ...params]))[0][0];

/** Runs the Worker's alarm now. The Go vault sweeps on its own timer instead. */
export async function runAlarm() {
  if (isGo) throw new Error("the Go vault has no alarm to run");
  const response = await fetch(base + "/__test/alarm", { method: "POST" });
  if (!response.ok) throw new Error(`alarm: ${response.status}`);
}

/**
 * One request. `token` is a mod token, `server` a game server (with `.player`
 * set to act for one), `session` a dashboard cookie value. `admin: true` sends
 * it to the admin origin. `body` is sent as JSON, `raw` as it is.
 */
export async function api(method, path, { token, server, session, admin, body, raw, headers = {} } = {}) {
  const all = { ...headers };
  if (token) all.Authorization = `Bearer ${token}`;
  if (server) all.Authorization = `Server ${server.secret}`;
  if (server?.player) all["X-Vault-Player"] = server.player;
  if (session) all.Cookie = [`session=${session}`, all.Cookie].filter(Boolean).join("; ");
  const response = await fetch((admin ? adminBase : base) + path, {
    method,
    headers: all,
    redirect: "manual",
    body: raw ?? (body === undefined ? undefined : JSON.stringify(body)),
  });
  const text = await response.text();
  let parsed = text.trim();
  if ((response.headers.get("content-type") ?? "").startsWith("application/json") && parsed !== "") {
    try {
      parsed = JSON.parse(text);
    } catch {}
  }
  return { status: response.status, body: parsed, headers: response.headers };
}

/** A player with a wallet, vault capacity and a mod token for `game`. On the Worker, allowed unless `allowed: false`. */
export async function makePlayer({ game = "minecraft", discordId, allowed = true, slots = 25, balance = 0 } = {}) {
  const id = `p-${randomUUID()}`;
  const discord = discordId ?? `d-${id}`;
  await sql(
    ["INSERT INTO players (id, discord_id, username) VALUES (?, ?, ?)", id, discord, id],
    ["INSERT INTO wallets (player_id, balance) VALUES (?, ?)", id, balance],
    ["INSERT INTO vault_capacities (player_id, slots) VALUES (?, ?)", id, slots],
  );
  if (!isGo && allowed) await sql(["INSERT OR IGNORE INTO allowed_players (discord_id) VALUES (?)", discord]);
  return { id, discordId: discord, token: await makeToken(id, game) };
}

export async function makeToken(playerId, game = "minecraft") {
  const token = randomBytes(32).toString("hex");
  await sql(["INSERT INTO adapter_tokens (token_hash, player_id, label, game_id) VALUES (?, ?, 'test', ?)", hash(token), playerId, game]);
  return token;
}

/** A dashboard session cookie value for a player. */
export async function makeSession(playerId) {
  if (isGo) return execFileSync(process.env.GO_SESSION_BIN, [process.env.DB_PATH, playerId]).toString();
  const token = randomBytes(32).toString("hex");
  await sql(["INSERT INTO web_sessions (token_hash, player_id, expires_at) VALUES (?, ?, datetime('now', '+1 day'))", hash(token), playerId]);
  return token;
}

/** A signed-in administrator. */
export async function makeAdmin() {
  let player = await one("SELECT id FROM players WHERE discord_id = ?", adminDiscordId);
  if (!player) player = await makePlayer({ discordId: adminDiscordId });
  return { id: player.id, session: await makeSession(player.id) };
}

export async function makeServer(game = "minecraft") {
  const id = `s-${randomUUID()}`;
  const secret = randomBytes(32).toString("hex");
  await sql(["INSERT INTO game_servers (id, name, game_id, secret_hash) VALUES (?, 'test', ?, ?)", id, game, hash(secret)]);
  return { id, secret };
}

export async function approve(server, player, subjectId = `subject-${player.id}`.slice(0, 64)) {
  await sql(["INSERT INTO server_grants (server_id, player_id, subject_id, subject_name) VALUES (?, ?, ?, 'n')", server.id, player.id, subjectId]);
}

export async function makeItem(player, overrides = {}) {
  const item = {
    category: "Weapon",
    subcategory: "Sword",
    tier: 4,
    material: "Iron",
    stats: { durability: 0.8 },
    quantity: 1,
    game: "minecraft",
    originItemId: "x",
    tags: [],
    vaultState: "Stored",
    ...overrides,
  };
  const id = `i-${randomUUID()}`;
  await sql([
    `INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, material, stats_json, quantity,
     origin_game, origin_item_id, tags_json, vault_state) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
    id,
    player.id,
    item.category,
    item.subcategory,
    item.tier,
    item.material,
    JSON.stringify(item.stats),
    item.quantity,
    item.game,
    item.originItemId,
    JSON.stringify(item.tags),
    item.vaultState,
  ]);
  return id;
}

export const itemRow = (id) => one("SELECT * FROM canonical_items WHERE id = ?", id);
export const balanceOf = async (player) => (await one("SELECT balance FROM wallets WHERE player_id = ?", player.id)).balance;
