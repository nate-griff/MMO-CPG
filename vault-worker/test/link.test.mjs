// Linking a player's own mod and game servers, and ending those links.
//
// POST /api/adapter/link/start allows a burst of 5 per address, so each startMod
// comes from an address of its own.
import assert from "node:assert/strict";
import { randomBytes, randomUUID } from "node:crypto";
import { test } from "node:test";
import { api, approve, makePlayer, makeServer, makeSession, one, sql } from "./harness.mjs";

const badBody = "invalid request body";
const usedUp = "code already used or expired";
const badCode = "invalid or expired code";
const code16 = /^[0-9a-f]{16}$/;

function answers(response, status, body) {
  assert.deepEqual([response.status, response.body], [status, body]);
}

const newCode = () => randomBytes(8).toString("hex");

const from = (address) => ({ "CF-Connecting-IP": address });
let calls = 0;

const startMod = (options = {}) => api("POST", "/api/adapter/link/start", { ...options, headers: from(`203.0.113.${++calls}`) });

/** A mod's code. `minutes` until it expires, negative for one that has. */
async function modCode({ status = "Pending", player, game = "minecraft", minutes = 10 } = {}) {
  const code = newCode();
  await sql([
    "INSERT INTO device_links (code, player_id, status, game_id, expires_at) VALUES (?, ?, ?, ?, datetime('now', ?))",
    code, player?.id ?? null, status, game, `${minutes} minutes`,
  ]);
  return code;
}

async function serverCode(server, subjectId, { status = "Pending", player, minutes = 10, name = "Steve" } = {}) {
  const code = newCode();
  await sql([
    `INSERT INTO server_link_codes (code, server_id, subject_id, subject_name, player_id, status, expires_at)
     VALUES (?, ?, ?, ?, ?, ?, datetime('now', ?))`,
    code, server.id, subjectId, name, player?.id ?? null, status, `${minutes} minutes`,
  ]);
  return code;
}

async function signedIn(options) {
  const player = await makePlayer(options);
  return { ...player, session: await makeSession(player.id) };
}

const pollMod = (code) => api("POST", "/api/adapter/link/poll", { body: { code } });
const pollServer = (server, code) => api("POST", "/api/server/link/poll", { server, body: { code } });
const startServer = (server, subjectId, subjectName = "Steve") =>
  api("POST", "/api/server/link/start", { server, body: { subjectId, subjectName } });
const confirm = (player, body) => api("POST", "/api/players/me/link-device", { session: player.session, body });
const preview = (player, body) => api("POST", "/api/players/me/link-device/preview", { session: player.session, body });
const lookUp = (server, subjectId) => api("GET", `/api/server/players/${subjectId}`, { server });
const links = async (player) => (await api("GET", "/api/players/me/links", { session: player.session })).body;
const statusOf = async (table, code) => (await one(`SELECT status FROM ${table} WHERE code = ?`, code)).status;
const subject = () => randomUUID();

function expiresInTenMinutes(expiresAt) {
  assert.match(expiresAt, /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$/);
  const left = Date.parse(expiresAt) - Date.now();
  assert.ok(left > 9 * 60_000 && left <= 10 * 60_000 + 1_000, `${left} ms left`);
}

// --- A player's own mod

test("a mod links from start to a working token, once", async () => {
  const player = await signedIn();
  const started = await startMod();
  assert.equal(started.status, 200);
  assert.deepEqual(Object.keys(started.body).sort(), ["code", "expiresAt"]);
  const { code, expiresAt } = started.body;
  assert.match(code, code16);
  expiresInTenMinutes(expiresAt);

  answers(await pollMod(code), 202, { status: "pending" });
  answers(await preview(player, { code }), 200, { kind: "client", gameId: "minecraft" });
  answers(await pollMod(code), 202, { status: "pending" });
  answers(await confirm(player, { code }), 200, "");
  answers(await confirm(player, { code }), 400, badCode);
  answers(await preview(player, { code }), 400, badCode);

  const issued = await pollMod(code);
  assert.equal(issued.status, 200);
  assert.deepEqual(Object.keys(issued.body).sort(), ["playerId", "token"]);
  assert.equal(issued.body.playerId, player.id);
  assert.match(issued.body.token, /^[0-9a-f]{64}$/);
  answers(await pollMod(code), 410, usedUp);

  const rows = (await sql(["SELECT label, game_id FROM adapter_tokens WHERE player_id = ? AND label <> 'test'", player.id]))[0];
  assert.deepEqual(rows, [{ label: "minecraft mod", game_id: "minecraft" }]);
  // Past authentication, which would be a 401.
  assert.equal((await api("GET", "/api/nothing", { token: issued.body.token })).status, 404);
});

test("a mod's link is for the game it names", async () => {
  const player = await signedIn();
  const { code } = (await startMod({ body: { gameId: "stardew-valley" } })).body;
  answers(await preview(player, { code }), 200, { kind: "client", gameId: "stardew-valley" });
  answers(await confirm(player, { code }), 200, "");
  assert.equal((await pollMod(code)).status, 200);
  const token = await one("SELECT label, game_id FROM adapter_tokens WHERE player_id = ? AND label <> 'test'", player.id);
  assert.deepEqual(token, { label: "stardew-valley mod", game_id: "stardew-valley" });
});

test("a mod's start refuses a bad body", async () => {
  // 33 characters, 66 bytes: the limit counts bytes.
  for (const options of [{ raw: "{" }, { body: { gameId: "é".repeat(33) } }, { body: { gameId: 5 } }]) {
    answers(await startMod(options), 400, badBody);
  }
});

test("a mod's poll refuses a bad body and a code it does not know", async () => {
  for (const options of [{}, { raw: "{" }, { raw: "[]" }, { body: {} }, { body: { code: "" } }, { body: { code: 1 } }]) {
    answers(await api("POST", "/api/adapter/link/poll", options), 400, badBody);
  }
  answers(await pollMod(newCode()), 404, "unknown code");
});

test("a mod's code dies ten minutes after it was made, approved or not", async () => {
  const player = await signedIn();
  const pending = await modCode({ minutes: -1 });
  answers(await pollMod(pending), 410, usedUp);
  answers(await preview(player, { code: pending }), 400, badCode);
  answers(await confirm(player, { code: pending }), 400, badCode);
  assert.notEqual(await statusOf("device_links", pending), "Confirmed");

  answers(await pollMod(await modCode({ status: "Confirmed", player, minutes: -1 })), 410, usedUp);
  answers(await pollMod(await modCode({ status: "Expired" })), 410, usedUp);
  const { n } = await one("SELECT COUNT(*) AS n FROM adapter_tokens WHERE player_id = ? AND label <> 'test'", player.id);
  assert.equal(n, 0);
});

test("polls racing for an approved code get one token between them", async () => {
  const player = await signedIn();
  const code = await modCode({ status: "Confirmed", player });
  const responses = await Promise.all(Array.from({ length: 8 }, () => pollMod(code)));
  assert.equal(responses.filter((r) => r.status === 200).length, 1);
  const { n } = await one("SELECT COUNT(*) AS n FROM adapter_tokens WHERE player_id = ? AND label <> 'test'", player.id);
  assert.equal(n, 1);
});

// --- The dashboard's side

test("the dashboard routes need a dashboard session, and a mod token is not one", async () => {
  const player = await makePlayer();
  for (const [method, path] of [
    ["POST", "/api/players/me/link-device"],
    ["POST", "/api/players/me/link-device/preview"],
    ["GET", "/api/players/me/links"],
    ["DELETE", "/api/players/me/links/x"],
    ["POST", "/api/players/me/adapter-tokens/revoke"],
  ]) {
    answers(await api(method, path), 401, "unauthorized");
    answers(await api(method, path, { token: player.token }), 401, "unauthorized");
  }
});

test("preview and confirm refuse a bad body and an unknown code", async () => {
  const player = await signedIn();
  for (const path of ["/api/players/me/link-device", "/api/players/me/link-device/preview"]) {
    for (const options of [{}, { raw: "{" }, { body: {} }, { body: { code: "" } }, { body: { code: 1 } }]) {
      answers(await api("POST", path, { session: player.session, ...options }), 400, badBody);
    }
    answers(await api("POST", path, { session: player.session, body: { code: newCode() } }), 400, badCode);
  }
});

// --- Game servers

test("the server routes need a registered server's secret", async () => {
  const player = await makePlayer();
  const revoked = await makeServer();
  await sql(["UPDATE game_servers SET revoked_at = CURRENT_TIMESTAMP WHERE id = ?", revoked.id]);
  for (const [method, path] of [
    ["POST", "/api/server/link/start"],
    ["POST", "/api/server/link/poll"],
    ["GET", "/api/server/players/x"],
    ["POST", "/api/server/players/x/unlink"],
  ]) {
    for (const who of [{}, { token: player.token }, { server: { secret: "wrong" } }, { server: revoked }]) {
      answers(await api(method, path, who), 401, "unauthorized");
    }
  }
});

test("a game server links a player from start to acting for them", async () => {
  const player = await signedIn();
  const server = await makeServer();
  const steve = subject();
  answers(await lookUp(server, steve), 404, "not linked");

  const started = await startServer(server, steve);
  assert.equal(started.status, 200);
  assert.deepEqual(Object.keys(started.body).sort(), ["code", "expiresAt"]);
  const { code, expiresAt } = started.body;
  assert.match(code, code16);
  expiresInTenMinutes(expiresAt);

  answers(await pollServer(server, code), 202, { status: "pending" });
  answers(await preview(player, { code }), 200, {
    kind: "server", gameId: "minecraft", serverId: server.id, serverName: "test", subjectId: steve, subjectName: "Steve",
  });
  answers(await confirm(player, { code, serverId: server.id, subjectId: steve }), 200, "");
  answers(await confirm(player, { code, serverId: server.id, subjectId: steve }), 400, badCode);
  answers(await pollServer(server, code), 200, { playerId: player.id });
  answers(await pollServer(server, code), 410, usedUp);

  answers(await lookUp(server, steve), 200, { playerId: player.id, username: player.id });
  const acting = await api("GET", "/api/nothing", { server: { ...server, player: player.id } });
  assert.equal(acting.status, 404);

  const [link, ...rest] = await links(player);
  assert.equal(rest.length, 0);
  assert.match(link.createdAt, /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$/);
  assert.match(link.lastUsedAt, /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$/);
  delete link.createdAt;
  delete link.lastUsedAt;
  assert.deepEqual(link, { serverId: server.id, serverName: "test", gameId: "minecraft", subjectId: steve, subjectName: "Steve" });
});

test("a server's start refuses a bad body and names that do not print", async () => {
  const server = await makeServer();
  const post = (options) => api("POST", "/api/server/link/start", { server, ...options });
  for (const options of [
    {},
    { raw: "{" },
    { body: {} },
    { body: { subjectId: "a" } },
    { body: { subjectName: "Steve" } },
    { body: { subjectId: "", subjectName: "Steve" } },
    { body: { subjectId: "a b", subjectName: "Steve" } },
    { body: { subjectId: "a\n", subjectName: "Steve" } },
    { body: { subjectId: "a".repeat(65), subjectName: "Steve" } },
    { body: { subjectId: "a", subjectName: "  " } },
    { body: { subjectId: "a", subjectName: "x".repeat(65) } },
    { body: { subjectId: "a", subjectName: "Ste\u202eve" } },
    { body: { subjectId: "a", subjectName: "Ste\u00a0ve" } },
    { body: { subjectId: "a", subjectName: "Ste\nve" } },
    { body: { subjectId: "a", subjectName: 5 } },
  ]) {
    answers(await post(options), 400, badBody);
  }
  // 64 characters of two UTF-16 units each: the limit counts characters.
  for (const name of ["x".repeat(64), "🐔".repeat(64), "Zoë the 2nd", "農夫"]) {
    assert.equal((await startServer(server, subject(), name)).status, 200, name);
  }
});

test("a server's start is limited per server and game account", async () => {
  const [server, other] = [await makeServer(), await makeServer()];
  const steve = subject();
  // A refused body costs nothing.
  for (let i = 0; i < 6; i++) answers(await startServer(server, steve, ""), 400, badBody);
  for (let i = 0; i < 5; i++) assert.equal((await startServer(server, steve)).status, 200);
  answers(await startServer(server, steve), 429, "too many requests");
  assert.equal((await startServer(server, subject())).status, 200);
  assert.equal((await startServer(other, steve)).status, 200);
});

test("a server polls only its own codes", async () => {
  const player = await makePlayer();
  const [server, other] = [await makeServer(), await makeServer()];
  for (const options of [{}, { raw: "{" }, { body: {} }, { body: { code: "" } }]) {
    answers(await api("POST", "/api/server/link/poll", { server, ...options }), 400, badBody);
  }
  answers(await pollServer(server, newCode()), 404, "unknown code");
  answers(await pollServer(other, await serverCode(server, subject())), 404, "unknown code");
  answers(await pollServer(server, await modCode({ status: "Confirmed", player })), 404, "unknown code");
});

test("a server's code dies ten minutes after it was made, approved or not", async () => {
  const player = await signedIn();
  const server = await makeServer();
  const steve = subject();
  const pending = await serverCode(server, steve, { minutes: -1 });
  answers(await pollServer(server, pending), 410, usedUp);
  answers(await preview(player, { code: pending }), 400, badCode);
  answers(await confirm(player, { code: pending, serverId: server.id, subjectId: steve }), 400, badCode);

  await approve(server, player, steve);
  answers(await pollServer(server, await serverCode(server, steve, { status: "Confirmed", player, minutes: -1 })), 410, usedUp);
});

test("a server's code never becomes a player's own token", async () => {
  const player = await signedIn();
  const server = await makeServer();
  const steve = subject();
  const code = await serverCode(server, steve);
  answers(await pollMod(code), 404, "unknown code");
  answers(await confirm(player, { code }), 400, "this code links a game server: reload this page and enter it again");
  assert.equal(await statusOf("server_link_codes", code), "Pending");
  answers(await confirm(player, { code, serverId: server.id, subjectId: steve }), 200, "");
  answers(await pollMod(code), 404, "unknown code");
});

test("a server's code is approved only with the server and account it was shown for", async () => {
  const player = await signedIn();
  const [server, other] = [await makeServer(), await makeServer()];
  const steve = subject();
  const code = await serverCode(server, steve);
  for (const body of [
    { code, serverId: other.id, subjectId: steve },
    { code, serverId: server.id, subjectId: subject() },
    { code, serverId: server.id },
    { code, subjectId: steve },
    { code: await modCode(), serverId: server.id, subjectId: steve },
  ]) {
    answers(await confirm(player, body), 400, badCode);
  }
  assert.equal(await statusOf("server_link_codes", code), "Pending");
  assert.deepEqual(await links(player), []);
});

test("a revoked server's code cannot be seen or approved", async () => {
  const player = await signedIn();
  const server = await makeServer();
  const steve = subject();
  const code = await serverCode(server, steve);
  await sql(["UPDATE game_servers SET revoked_at = CURRENT_TIMESTAMP WHERE id = ?", server.id]);
  answers(await preview(player, { code }), 400, badCode);
  answers(await confirm(player, { code }), 400, badCode);
  answers(await confirm(player, { code, serverId: server.id, subjectId: steve }), 400, badCode);
});

test("a new approval replaces the earlier one of that account and of that player", async () => {
  const [first, second] = [await signedIn(), await signedIn()];
  const server = await makeServer();
  const [steve, alex] = [subject(), subject()];
  const link = async (player, subjectId) => {
    const code = await serverCode(server, subjectId);
    answers(await confirm(player, { code, serverId: server.id, subjectId }), 200, "");
    return code;
  };
  const firstCode = await link(first, steve);
  await link(second, steve);
  answers(await lookUp(server, steve), 200, { playerId: second.id, username: second.id });
  assert.deepEqual(await links(first), []);
  // Approved, then taken over before the server asked.
  answers(await pollServer(server, firstCode), 410, usedUp);

  await link(second, alex);
  answers(await lookUp(server, steve), 404, "not linked");
  assert.deepEqual((await links(second)).map((l) => l.subjectId), [alex]);
});

test("an approval idle for 90 days no longer counts", async () => {
  const player = await signedIn();
  const server = await makeServer();
  const steve = subject();
  await approve(server, player, steve);
  await sql(["UPDATE server_grants SET created_at = datetime('now', '-91 days') WHERE server_id = ?", server.id]);
  answers(await lookUp(server, steve), 404, "not linked");
  assert.deepEqual(await links(player), []);
  answers(await pollServer(server, await serverCode(server, steve, { status: "Confirmed", player })), 410, usedUp);

  await sql(["UPDATE server_grants SET last_used_at = CURRENT_TIMESTAMP WHERE server_id = ?", server.id]);
  assert.equal((await lookUp(server, steve)).status, 200);
});

// --- Ending links

test("a server ends one account's link, and may ask twice", async () => {
  const [player, bystander] = [await signedIn(), await signedIn()];
  const [server, other] = [await makeServer(), await makeServer()];
  const [steve, alex] = [subject(), subject()];
  await approve(server, player, steve);
  await approve(other, player, steve);
  await approve(server, bystander, alex);
  const unlink = () => api("POST", `/api/server/players/${steve}/unlink`, { server });
  answers(await unlink(), 200, { revoked: 1 });
  answers(await unlink(), 200, { revoked: 0 });
  answers(await lookUp(server, steve), 404, "not linked");
  assert.equal((await lookUp(other, steve)).status, 200);
  assert.equal((await lookUp(server, alex)).status, 200);
});

test("a player lists their servers, oldest first, and ends one", async () => {
  const [player, bystander] = [await signedIn(), await signedIn()];
  const [older, newer, revoked] = [await makeServer("stardew-valley"), await makeServer(), await makeServer()];
  assert.deepEqual(await links(player), []);
  for (const server of [newer, older, revoked]) await approve(server, player);
  await approve(newer, bystander);
  await sql(
    ["UPDATE server_grants SET created_at = '2030-01-02 03:04:05' WHERE server_id = ?", older.id],
    ["UPDATE server_grants SET created_at = '2030-01-02 03:04:06' WHERE server_id = ?", newer.id],
    ["UPDATE game_servers SET revoked_at = CURRENT_TIMESTAMP WHERE id = ?", revoked.id],
  );
  const listed = await links(player);
  assert.deepEqual(listed.map((l) => l.serverId), [older.id, newer.id]);
  assert.deepEqual(listed[0], {
    serverId: older.id, serverName: "test", gameId: "stardew-valley",
    subjectId: `subject-${player.id}`.slice(0, 64), subjectName: "n", createdAt: "2030-01-02T03:04:05Z",
  });

  const remove = (id) => api("DELETE", `/api/players/me/links/${id}`, { session: player.session });
  answers(await remove(older.id), 200, "");
  answers(await remove(older.id), 404, "not linked to this server");
  answers(await remove("nothing"), 404, "not linked to this server");
  assert.deepEqual((await links(player)).map((l) => l.serverId), [newer.id]);
  answers(await api("GET", "/api/nothing", { server: { ...older, player: player.id } }), 403, "this player has not approved this server");
  assert.equal((await links(bystander)).length, 1);
});

test("a player ends every link at once, approved codes included", async () => {
  const [player, bystander] = [await signedIn(), await signedIn()];
  const server = await makeServer();
  await approve(server, player);
  await approve(server, bystander);
  const code = await modCode({ status: "Confirmed", player });
  const others = await modCode({ status: "Confirmed", player: bystander });
  const revoke = () => api("POST", "/api/players/me/adapter-tokens/revoke", { session: player.session });
  answers(await revoke(), 200, { revoked: 2 });
  answers(await revoke(), 200, { revoked: 0 });
  answers(await api("GET", "/api/nothing", { token: player.token }), 401, "unauthorized");
  answers(await pollMod(code), 410, usedUp);
  assert.deepEqual(await links(player), []);

  assert.equal((await api("GET", "/api/nothing", { token: bystander.token })).status, 404);
  assert.equal((await pollMod(others)).status, 200);
  assert.equal((await links(bystander)).length, 1);
});

// --- Game accounts, old codes and the allowlist

test("a mod may say which game account it links, and the token keeps it", async () => {
  const player = await signedIn();
  const linked = async (body) => {
    const started = await startMod({ body });
    assert.equal(started.status, 200);
    const { code } = started.body;
    const kept = await one("SELECT subject_id, subject_name FROM device_links WHERE code = ?", code);
    answers(await confirm(player, { code }), 200, "");
    const { token } = (await pollMod(code)).body;
    const row = await one("SELECT subject_id, subject_name FROM adapter_tokens WHERE player_id = ? ORDER BY rowid DESC LIMIT 1", player.id);
    assert.match(token, /^[0-9a-f]{64}$/);
    assert.deepEqual(row, kept);
    return row;
  };
  assert.deepEqual(await linked({ gameId: "stardew-valley", subjectId: "-8123456789", subjectName: "Zoë the 2nd" }), {
    subject_id: "-8123456789",
    subject_name: "Zoë the 2nd",
  });
  assert.deepEqual(await linked({ subjectId: "a".repeat(64) }), { subject_id: "a".repeat(64), subject_name: null });
  assert.deepEqual(await linked({ subjectId: "", subjectName: null }), { subject_id: null, subject_name: null });
  assert.deepEqual(await linked(undefined), { subject_id: null, subject_name: null });
});

test("a game account that cannot be shown is left out, and the link still starts", async () => {
  for (const body of [
    { subjectId: "a b" },
    { subjectId: "a".repeat(65) },
    { subjectName: " " },
    { subjectName: "x".repeat(65) },
    { subjectName: "Ste\u202eve" },
  ]) {
    const started = await startMod({ body });
    assert.equal(started.status, 200);
    const kept = await one("SELECT subject_id, subject_name FROM device_links WHERE code = ?", started.body.code);
    assert.deepEqual(kept, { subject_id: null, subject_name: null });
  }
  for (const body of [{ subjectId: 5 }, { subjectName: 5 }]) answers(await startMod({ body }), 400, badBody);
});

test("starting a link clears codes that ended over a day ago", async () => {
  const server = await makeServer();
  const [oldMod, newMod] = [await modCode({ minutes: -1441 }), await modCode({ minutes: -1400 })];
  const [oldServer, newServer] = [
    await serverCode(server, subject(), { minutes: -1441 }),
    await serverCode(server, subject(), { minutes: -1400 }),
  ];
  assert.equal((await startServer(server, subject())).status, 200);
  answers(await pollMod(oldMod), 404, "unknown code");
  answers(await pollMod(newMod), 410, usedUp);
  answers(await pollServer(server, oldServer), 404, "unknown code");
  answers(await pollServer(server, newServer), 410, usedUp);
});

test("a player taken off the allowlist cannot manage links", async () => {
  const player = await signedIn({ allowed: false });
  answers(await confirm(player, { code: await modCode() }), 401, "unauthorized");
  answers(await api("GET", "/api/players/me/links", { session: player.session }), 401, "unauthorized");
});

test("a mod's start is limited, whatever it sends", async () => {
  const send = (address = "198.51.100.1") => api("POST", "/api/adapter/link/start", { raw: "{", headers: from(address) });
  const seen = [];
  for (let i = 0; i < 6; i++) seen.push(await send());
  for (const response of seen.slice(0, 5)) answers(response, 400, badBody);
  answers(seen[5], 429, "too many requests");
  answers(await send("198.51.100.2"), 400, badBody);
  // Polling has its own, much larger, allowance.
  answers(await pollMod(newCode()), 404, "unknown code");
});

test("a mod's polling is limited by address", async () => {
  const send = (address = "198.51.100.3") => api("POST", "/api/adapter/link/poll", { raw: "{", headers: from(address) });
  let allowed = 0;
  let response = await send();
  // It refills while this runs, so count rather than expect an exact number.
  while (response.status === 400 && allowed < 400) [allowed, response] = [allowed + 1, await send()];
  answers(response, 429, "too many requests");
  assert.ok(allowed >= 120, `only ${allowed} were allowed`);
  answers(await send("198.51.100.4"), 400, badBody);
});
