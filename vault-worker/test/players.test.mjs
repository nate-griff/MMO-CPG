// The allowlist and its Players tab. The Go vault has neither.
import assert from "node:assert/strict";
import { randomInt } from "node:crypto";
import { before, test } from "node:test";
import { adminDiscordId, api, approve, balanceOf, isGo, itemRow, makeAdmin, makeItem, makePlayer, makeServer, makeSession, makeToken, one, sql } from "./harness.mjs";

const skip = isGo && "the Go vault has no allowlist";
const newId = () => String(randomInt(1e14, 2e14));
const time = /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$/;

let admin;
before(async () => {
  if (!isGo) admin = await makeAdmin();
});

const send = (method, path, body) => api(method, path, { admin: true, session: admin.session, body });
const listed = async () => {
  const response = await send("GET", "/admin/players");
  assert.equal(response.status, 200, JSON.stringify(response.body));
  return response.body;
};
const playerOf = async (id) => (await listed()).players.find((player) => player.discordId === id);
const requestOf = async (id) => (await listed()).requests.find((request) => request.discordId === id);
const ask = (id, more = {}) =>
  sql([
    `INSERT INTO access_requests (discord_id, username, avatar_url, last_attempt_at) VALUES (?, ?, ?, datetime('now', ?))`,
    id,
    more.username ?? "asker",
    more.avatar ?? null,
    more.age ?? "-0 days",
  ]);
function expect(response, status, body) {
  assert.equal(response.status, status, JSON.stringify(response.body));
  if (body !== undefined) assert.deepEqual(response.body, body);
}

test("the player list is for administrators", { skip }, async () => {
  const player = await makePlayer();
  const session = await makeSession(player.id);
  const routes = [["GET", "/admin/players"], ["POST", "/admin/players"], ["DELETE", `/admin/players/${player.discordId}`], ["DELETE", "/admin/access-requests/1"]];
  for (const [method, path] of routes) {
    expect(await api(method, path, { admin: true }), 401, "unauthorized");
    expect(await api(method, path, { admin: true, session }), 403, "forbidden");
    expect(await api(method, path, { admin: true, token: player.token }), 401, "unauthorized");
  }
  assert.ok(await playerOf(player.discordId));
});

test("administrators are listed once they have an account", { skip }, async () => {
  const mine = (await listed()).players.filter((player) => player.discordId === adminDiscordId);
  assert.equal(mine.length, 1);
  assert.equal(mine[0].admin, true);
  assert.match(mine[0].addedAt, time);
  await sql(["DELETE FROM allowed_players WHERE discord_id = ?", adminDiscordId]);
  const without = await playerOf(adminDiscordId);
  assert.equal(without.admin, true);
  assert.match(without.addedAt, time);
});

test("a player's live links are listed, with unknown names null", { skip }, async () => {
  const player = await makePlayer({ game: "stardew" });
  await sql(["UPDATE players SET avatar_url = 'https://cdn.example/a.png' WHERE id = ?", player.id]);
  await makeToken(player.id, "minecraft");
  await sql(["UPDATE adapter_tokens SET subject_id = 'uuid-1', subject_name = 'Steve', last_used_at = CURRENT_TIMESTAMP WHERE player_id = ? AND game_id = 'minecraft'", player.id]);
  const server = await makeServer();
  await approve(server, player, "uuid-2");

  // None of these work any more.
  const [revoked, idle, ended] = [await makeServer(), await makeServer(), await makeServer()];
  for (const old of [revoked, idle, ended]) await approve(old, player);
  for (const game of ["old-revoked", "old-idle"]) await makeToken(player.id, game);
  await sql(
    ["UPDATE game_servers SET revoked_at = CURRENT_TIMESTAMP WHERE id = ?", revoked.id],
    ["UPDATE server_grants SET created_at = datetime('now', '-91 days') WHERE server_id = ?", idle.id],
    ["UPDATE server_grants SET revoked_at = CURRENT_TIMESTAMP WHERE server_id = ?", ended.id],
    ["UPDATE adapter_tokens SET revoked_at = CURRENT_TIMESTAMP WHERE player_id = ? AND game_id = 'old-revoked'", player.id],
    ["UPDATE adapter_tokens SET created_at = datetime('now', '-91 days') WHERE player_id = ? AND game_id = 'old-idle'", player.id],
  );

  const found = await playerOf(player.discordId);
  assert.deepEqual(Object.keys(found), ["discordId", "username", "avatarUrl", "admin", "addedAt", "links"]);
  assert.equal(found.username, player.id);
  assert.equal(found.avatarUrl, "https://cdn.example/a.png");
  assert.equal(found.admin, false);
  assert.equal(found.links.length, 3);
  const link = (kind, gameId) => {
    const { createdAt, ...rest } = found.links.find((l) => l.kind === kind && l.gameId === gameId);
    assert.match(createdAt, time);
    return rest;
  };
  assert.deepEqual(link("server", "minecraft"), {
    kind: "server", gameId: "minecraft", serverName: "test", subjectId: "uuid-2", subjectName: "n", lastUsedAt: null,
  });
  assert.deepEqual(link("mod", "stardew"), {
    kind: "mod", gameId: "stardew", serverName: null, subjectId: null, subjectName: null, lastUsedAt: null,
  });
  const { lastUsedAt, ...used } = link("mod", "minecraft");
  assert.match(lastUsedAt, time);
  assert.deepEqual(used, { kind: "mod", gameId: "minecraft", serverName: null, subjectId: "uuid-1", subjectName: "Steve" });
});

test("someone can be added by Discord ID before they sign in", { skip }, async () => {
  const id = newId();
  expect(await send("POST", "/admin/players", { discordId: ` ${id} ` }), 200, "");
  expect(await send("POST", "/admin/players", { discordId: id }), 200);
  const { addedAt, ...rest } = await playerOf(id);
  assert.match(addedAt, time);
  assert.deepEqual(rest, { discordId: id, username: null, avatarUrl: null, admin: false, links: [] });
  assert.equal((await one("SELECT added_by FROM allowed_players WHERE discord_id = ?", id)).added_by, adminDiscordId);
});

test("what does not look like a Discord ID is refused", { skip }, async () => {
  for (const discordId of [undefined, null, "", " ", "someone", "12a", "-1", "1 2", "1".repeat(33), "١٢٣"]) {
    expect(await send("POST", "/admin/players", { discordId }), 400, "a Discord ID is 1 to 32 digits");
  }
  expect(await send("POST", "/admin/players", { discordId: 123 }), 400, "invalid request body");
  expect(await send("POST", "/admin/players", { discordId: "1".repeat(32) }), 200);
});

test("requests are listed until they are approved, dismissed or old", { skip }, async () => {
  const [approved, dismissed, old] = [newId(), newId(), newId()];
  await ask(approved, { username: "Ann", avatar: "https://cdn.example/ann.png" });
  await ask(dismissed);
  await ask(old, { age: "-31 days" });

  const { requestedAt, lastAttemptAt, ...rest } = await requestOf(approved);
  assert.match(requestedAt, time);
  assert.match(lastAttemptAt, time);
  assert.deepEqual(rest, { discordId: approved, username: "Ann", avatarUrl: "https://cdn.example/ann.png" });
  assert.equal(await requestOf(old), undefined);
  assert.equal(await playerOf(approved), undefined);

  expect(await send("POST", "/admin/players", { discordId: approved }), 200);
  assert.equal(await requestOf(approved), undefined);
  const player = await playerOf(approved);
  assert.equal(player.username, "Ann");
  assert.equal(player.avatarUrl, "https://cdn.example/ann.png");
  // Taken back before they signed in: gone, not waiting again.
  expect(await send("DELETE", `/admin/players/${approved}`), 200);
  assert.equal(await requestOf(approved), undefined);

  expect(await send("DELETE", `/admin/access-requests/${dismissed}`), 200, "");
  assert.equal(await requestOf(dismissed), undefined);
  assert.equal(await playerOf(dismissed), undefined);
  expect(await send("DELETE", `/admin/access-requests/${dismissed}`), 404, "that request is gone");
});

test("a removed player is shut out at once and keeps what they own", { skip }, async () => {
  const player = await makePlayer({ balance: 70 });
  const item = await makeItem(player);
  const session = await makeSession(player.id);
  const server = await makeServer();
  await approve(server, player);
  const asServer = { server: { ...server, player: player.id } };
  // An unknown route is a 404 only to a caller the vault lets in.
  const status = async (options) => (await api("GET", "/api/nothing", options)).status;
  for (const options of [{ session }, { token: player.token }, asServer]) assert.equal(await status(options), 404);

  expect(await send("DELETE", `/admin/players/${player.discordId}`), 200, "");
  assert.equal(await playerOf(player.discordId), undefined);
  assert.equal(await status({ session }), 401);
  for (const options of [{ token: player.token }, asServer]) {
    expect(await api("GET", "/api/nothing", options), 403, "this account is not allowed to use this vault");
  }
  assert.equal((await one("SELECT COUNT(*) AS n FROM web_sessions WHERE player_id = ?", player.id)).n, 0);
  assert.equal(await balanceOf(player), 70);
  assert.equal((await itemRow(item)).vault_state, "Stored");
  expect(await send("DELETE", `/admin/players/${player.discordId}`), 404, "that player is not on the list");
});

test("removing one player leaves the others signed in", { skip }, async () => {
  const [gone, kept] = [await makePlayer(), await makePlayer()];
  const session = await makeSession(kept.id);
  expect(await send("DELETE", `/admin/players/${gone.discordId}`), 200);
  assert.equal((await api("GET", "/api/nothing", { session })).status, 404);
});

test("an administrator cannot be removed", { skip }, async () => {
  const message = "an administrator cannot be removed here: take them out of ADMIN_DISCORD_IDS first";
  expect(await send("DELETE", `/admin/players/${adminDiscordId}`), 400, message);
  assert.equal((await playerOf(adminDiscordId)).admin, true);
});
