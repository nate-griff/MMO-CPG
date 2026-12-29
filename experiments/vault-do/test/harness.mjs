// The same black-box tests run against the Durable Object port and the Go vault.
//   TARGET=worker (default): BASE_URL, TRIAL_KEY; the worker needs TEST_HOOKS=1.
//   TARGET=go: BASE_URL, DB_PATH (the running vault's SQLite file).
import { createHash, randomBytes, randomUUID } from "node:crypto";

export const target = process.env.TARGET ?? "worker";
export const base = process.env.BASE_URL ?? "http://127.0.0.1:8787";
const key = process.env.TRIAL_KEY ?? "k";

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
  if (target === "go") {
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
  const response = await fetch(base + "/__test/sql", {
    method: "POST",
    headers: { "X-Trial-Key": key },
    body: JSON.stringify({ statements }),
  });
  if (!response.ok) throw new Error(`seed failed: ${response.status} ${await response.text()}`);
  return (await response.json()).results;
}

export async function api(method, path, { token, server, body, raw, headers = {} } = {}) {
  const all = { "X-Trial-Key": key, ...headers };
  if (token) all.Authorization = `Bearer ${token}`;
  if (server) all.Authorization = `Server ${server.secret}`;
  if (server?.player) all["X-Vault-Player"] = server.player;
  const response = await fetch(base + path, {
    method,
    headers: all,
    body: raw ?? (body === undefined ? undefined : JSON.stringify(body)),
  });
  const text = await response.text();
  let parsed = text.trim();
  if ((response.headers.get("content-type") ?? "").startsWith("application/json")) parsed = JSON.parse(text);
  return { status: response.status, body: parsed, headers: response.headers };
}

const hash = (value) => createHash("sha256").update(value).digest("hex");

export async function makePlayer(game = "minecraft") {
  const id = `p-${randomUUID()}`;
  await sql(["INSERT INTO players (id, discord_id, username) VALUES (?, ?, ?)", id, `d-${id}`, id]);
  return { id, token: await makeToken(id, game) };
}

export async function makeToken(playerId, game = "minecraft") {
  const token = randomBytes(32).toString("hex");
  await sql([
    "INSERT INTO adapter_tokens (token_hash, player_id, label, game_id) VALUES (?, ?, 'test', ?)",
    hash(token),
    playerId,
    game,
  ]);
  return token;
}

export async function makeServer(game = "minecraft") {
  const id = `s-${randomUUID()}`;
  const secret = randomBytes(32).toString("hex");
  await sql(["INSERT INTO game_servers (id, name, game_id, secret_hash) VALUES (?, 'test', ?, ?)", id, game, hash(secret)]);
  return { id, secret };
}

export async function approve(server, player) {
  await sql([
    "INSERT INTO server_grants (server_id, player_id, subject_id, subject_name) VALUES (?, ?, ?, 'n')",
    server.id,
    player.id,
    `subject-${player.id}`,
  ]);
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
    ...overrides,
  };
  const id = `i-${randomUUID()}`;
  await sql([
    `INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, material, stats_json, quantity,
     origin_game, origin_item_id, tags_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'x', '[]')`,
    id,
    player.id,
    item.category,
    item.subcategory,
    item.tier,
    item.material,
    JSON.stringify(item.stats),
    item.quantity,
    item.game,
  ]);
  return id;
}

export async function itemRow(id) {
  const [[row]] = await sql(["SELECT * FROM canonical_items WHERE id = ?", id]);
  return row;
}

export async function sessionRow(id) {
  const [[row]] = await sql(["SELECT * FROM checkout_sessions WHERE id = ?", id]);
  return row;
}

export const states = async (...ids) => Promise.all(ids.map(async (id) => (await itemRow(id)).vault_state));

export const checkout = (player, itemIds, gameId = "minecraft") =>
  api("POST", "/api/sessions", { token: player.token, body: { gameId, itemIds } });

/** A player with items already checked out. */
export async function session(count = 2, itemOverrides = {}) {
  const player = await makePlayer();
  const items = [];
  for (let i = 0; i < count; i++) items.push(await makeItem(player, itemOverrides));
  const created = await checkout(player, items);
  if (created.status !== 200) throw new Error(`checkout: ${created.status} ${JSON.stringify(created.body)}`);
  return { player, items, id: created.body.id };
}

export const post = (s, action, body, extra = {}) =>
  api("POST", `/api/sessions/${s.id}/${action}`, { token: s.player.token, body, ...extra });

/** What the sweeper leaves behind for a session that heartbeated and went quiet. */
export async function abandon(s) {
  await sql(
    ["UPDATE checkout_sessions SET status = 'Abandoned' WHERE id = ?", s.id],
    ["UPDATE canonical_items SET vault_state = 'Locked' WHERE checked_out_to_session_id = ?", s.id],
  );
}
