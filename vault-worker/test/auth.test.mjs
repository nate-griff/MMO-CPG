// Signing in with Discord, and who gets in. In test/run.mjs the code sent to
// the callback is the Discord ID.
import assert from "node:assert/strict";
import { randomInt, randomUUID } from "node:crypto";
import { test } from "node:test";
import { adminBase, adminDiscordId, api, base, one, sql } from "./harness.mjs";

const newId = () => String(randomInt(1e14, 2e14));

function cookies(response) {
  const found = {};
  for (const line of response.headers.getSetCookie()) {
    const [pair, ...attributes] = line.split("; ");
    const at = pair.indexOf("=");
    found[pair.slice(0, at)] = { value: pair.slice(at + 1), attributes };
  }
  return found;
}

async function startLogin(admin) {
  const response = await api("GET", "/auth/discord/login", { admin });
  assert.equal(response.status, 302);
  return { url: new URL(response.headers.get("location")), cookie: cookies(response).oauth_state };
}

// Sign-ins are limited by address, so each has one of its own unless a test says.
const finish = (code, state, cookie, { address = `test-${randomUUID()}`, ...options } = {}) =>
  api("GET", `/auth/discord/callback?${new URLSearchParams({ code, state })}`, {
    ...options,
    headers: { "CF-Connecting-IP": address, ...(cookie ? { Cookie: `oauth_state=${cookie}` } : {}) },
  });

async function signIn(discordId, options = {}) {
  const { url, cookie } = await startLogin(options.admin);
  const response = await finish(discordId, url.searchParams.get("state"), cookie.value, options);
  return { ...response, session: cookies(response).session?.value };
}

const count = async (table, discordId) => (await one(`SELECT COUNT(*) AS n FROM ${table} WHERE discord_id = ?`, discordId)).n;
const inside = async (session, admin = false) => (await api("GET", admin ? "/admin/players" : "/api/nothing", { session, admin })).status;

test("login sends the browser to Discord with a state it must bring back", async () => {
  for (const [admin, origin] of [[false, base], [true, adminBase]]) {
    const { url, cookie } = await startLogin(admin);
    assert.equal(url.pathname, "/authorize");
    assert.equal(url.searchParams.get("client_id"), "test");
    assert.equal(url.searchParams.get("response_type"), "code");
    assert.equal(url.searchParams.get("scope"), "identify");
    assert.equal(url.searchParams.get("redirect_uri"), `${origin}/auth/discord/callback`);
    assert.match(cookie.value, /^[0-9a-f]{32}$/);
    assert.equal(url.searchParams.get("state"), cookie.value);
    for (const attribute of ["HttpOnly", "SameSite=Lax", "Path=/"]) assert.ok(cookie.attributes.includes(attribute), attribute);
  }
  assert.notEqual((await startLogin()).cookie.value, (await startLogin()).cookie.value);
});

test("a callback with a missing or wrong state is refused", async () => {
  const id = newId();
  const { cookie } = await startLogin();
  const { value } = cookie;
  for (const [state, sent] of [[value, undefined], ["other", value], ["", value], ["", ""], ["", undefined]]) {
    const response = await finish(id, state, sent);
    assert.equal(response.status, 400);
    assert.equal(response.body, "invalid oauth state");
    assert.equal(cookies(response).session, undefined);
  }
  assert.equal(await count("access_requests", id), 0);
});

test("sign-in callbacks are limited by address", async () => {
  const address = "203.0.113.9";
  const seen = [];
  for (let i = 0; i < 25; i++) seen.push((await finish("x", "wrong", "other", { address })).status);
  assert.deepEqual(seen.slice(0, 20), Array(20).fill(400));
  assert.equal(seen.at(-1), 429);
  assert.equal((await finish("x", "wrong", "other")).status, 400);
});

test("a code Discord refuses is a 502", async () => {
  const { url, cookie } = await startLogin();
  const response = await finish("", url.searchParams.get("state"), cookie.value);
  assert.equal(response.status, 502);
  assert.equal(response.body, "oauth exchange failed");
});

test("a Discord answer without an ID is a 502 and creates nobody", async () => {
  const response = await signIn("no-id");
  assert.deepEqual([response.status, response.body, response.session], [502, "invalid discord response", undefined]);
  assert.equal((await count("players", "")) + (await count("access_requests", "")), 0);
});

test("a Discord that never answers is a 502 after ten seconds", { timeout: 30_000 }, async () => {
  const response = await signIn("never-answer");
  assert.deepEqual([response.status, response.body], [502, "oauth exchange failed"]);
});

test("an administrator signs in without being approved, on both hosts", async () => {
  await sql(["DELETE FROM allowed_players WHERE discord_id = ?", adminDiscordId]);
  for (const admin of [true, false]) {
    const response = await signIn(adminDiscordId, { admin });
    assert.equal(response.status, 302);
    assert.equal(response.headers.get("location"), "/");
    assert.match(response.session, /^[0-9a-f]{64}$/);
    const set = cookies(response);
    assert.ok(set.session.attributes.includes("HttpOnly"));
    assert.ok(set.oauth_state.attributes.includes("Max-Age=0"));
    assert.equal(await inside(response.session, admin), admin ? 200 : 404);
  }
  assert.equal(await count("access_requests", adminDiscordId), 0);
});

test("a stranger waits, is approved, signs in and is set up", async () => {
  const admin = (await signIn(adminDiscordId, { admin: true })).session;
  const id = newId();
  for (let attempt = 0; attempt < 2; attempt++) {
    const waiting = await signIn(id);
    assert.equal(waiting.status, 403);
    assert.match(waiting.body, /^Waiting for approval/);
    assert.equal(waiting.session, undefined);
  }
  assert.equal(await count("access_requests", id), 1);
  assert.equal(await count("players", id), 0);
  const { requests } = (await api("GET", "/admin/players", { admin: true, session: admin })).body;
  assert.equal(requests.find((request) => request.discordId === id).username, `user-${id}`);

  assert.equal((await api("POST", "/admin/players", { admin: true, session: admin, body: { discordId: id } })).status, 200);
  const first = await signIn(id);
  assert.equal(first.status, 302);
  assert.equal(await inside(first.session), 404);
  assert.equal(await count("access_requests", id), 0);
  const made = await one(
    `SELECT p.username, w.balance, v.slots, (SELECT starting_slots FROM economy_config) AS starting FROM players p
     JOIN wallets w ON w.player_id = p.id JOIN vault_capacities v ON v.player_id = p.id WHERE p.discord_id = ?`,
    id,
  );
  assert.equal(made.username, `user-${id}`);
  assert.equal(made.balance, 0);
  assert.equal(made.slots, made.starting);

  await sql(["UPDATE players SET username = 'old' WHERE discord_id = ?", id]);
  const second = await signIn(id);
  assert.equal(await count("players", id), 1);
  assert.equal((await one("SELECT username FROM players WHERE discord_id = ?", id)).username, `user-${id}`);
  // Two browsers can be signed in at once.
  assert.equal(await inside(first.session), 404);
  assert.equal(await inside(second.session), 404);
});

test("an approved player is still no administrator", async () => {
  const id = newId();
  await sql(["INSERT INTO allowed_players (discord_id) VALUES (?)", id]);
  const response = await signIn(id, { admin: true });
  assert.equal(response.status, 302);
  assert.equal(await inside(response.session, true), 403);
});

test("a removed player loses their session and waits again", async () => {
  const admin = (await signIn(adminDiscordId, { admin: true })).session;
  const id = newId();
  await sql(["INSERT INTO allowed_players (discord_id) VALUES (?)", id]);
  const { session } = await signIn(id);
  const player = await one("SELECT id FROM players WHERE discord_id = ?", id);
  assert.equal((await api("DELETE", `/admin/players/${id}`, { admin: true, session: admin })).status, 200);
  assert.equal(await inside(session), 401);
  assert.equal((await signIn(id)).status, 403);
  assert.equal(await count("access_requests", id), 1);

  assert.equal((await api("POST", "/admin/players", { admin: true, session: admin, body: { discordId: id } })).status, 200);
  // The old cookie stays dead. A new sign-in finds the same account.
  assert.equal(await inside(session), 401);
  assert.equal((await signIn(id)).status, 302);
  assert.equal((await one("SELECT id FROM players WHERE discord_id = ?", id)).id, player.id);
});

test("signing in again ends the session that browser had", async () => {
  const id = newId();
  await sql(["INSERT INTO allowed_players (discord_id) VALUES (?)", id]);
  const { session } = await signIn(id);
  const again = await signIn(id, { session });
  assert.equal(await inside(session), 401);
  assert.equal(await inside(again.session), 404);
});

test("signing out and expiry end a session", async () => {
  const id = newId();
  await sql(["INSERT INTO allowed_players (discord_id) VALUES (?)", id]);
  const { session } = await signIn(id);
  const out = await api("POST", "/auth/logout", { session });
  assert.equal(out.status, 204);
  assert.ok(cookies(out).session.attributes.includes("Max-Age=0"));
  assert.equal(await inside(session), 401);

  // The admin site keeps a session of its own, and ends it the same way.
  const admin = (await signIn(adminDiscordId, { admin: true })).session;
  assert.equal(await inside(admin, true), 200);
  assert.equal((await api("POST", "/auth/logout", { admin: true, session: admin })).status, 204);
  assert.equal(await inside(admin, true), 401);

  const late = (await signIn(id)).session;
  await sql(["UPDATE web_sessions SET expires_at = datetime('now', '-1 second') WHERE player_id IN (SELECT id FROM players WHERE discord_id = ?)", id]);
  assert.equal(await inside(late), 401);
});

test("at most 100 requests are kept, each for 30 days", async () => {
  const stored = await sql(["SELECT * FROM access_requests"], ["DELETE FROM access_requests"]);
  try {
    const fill = [...Array(100).keys()].map((n) => ["INSERT INTO access_requests (discord_id, username) VALUES (?, 'x')", `9${n}`]);
    await sql(...fill);
    const late = newId();
    // Refused in the same words, but not kept.
    assert.equal((await signIn(late)).status, 403);
    assert.equal(await count("access_requests", late), 0);
    // Someone already waiting is still updated.
    assert.equal((await signIn("90")).status, 403);
    assert.equal((await one("SELECT username FROM access_requests WHERE discord_id = '90'")).username, "user-90");
    // The cap keeps out strangers only.
    await sql(["INSERT INTO allowed_players (discord_id) VALUES (?)", late]);
    assert.equal((await signIn(late)).status, 302);

    await sql(["UPDATE access_requests SET last_attempt_at = datetime('now', '-31 days') WHERE discord_id = '91'"]);
    const next = newId();
    assert.equal((await signIn(next)).status, 403);
    assert.equal(await count("access_requests", next), 1);
    assert.equal(await count("access_requests", "91"), 0);
  } finally {
    await sql(["DELETE FROM access_requests"], ...stored[0].map((r) => ["INSERT INTO access_requests (discord_id, username) VALUES (?, ?)", r.discord_id, r.username]));
  }
});

test("writes from another site are refused on both hosts, and change nothing", async () => {
  const { session } = await signIn(adminDiscordId, { admin: true });
  const id = newId();
  const add = (headers) => api("POST", "/admin/players", { admin: true, session, body: { discordId: id }, headers });
  const refused = [
    { Origin: "https://evil.example" },
    { Origin: "null" },
    { "Sec-Fetch-Site": "cross-site" },
    { "Sec-Fetch-Site": "same-site", Origin: base },
    // The player host is another site to the admin host.
    { Origin: base },
  ];
  for (const headers of refused) {
    const response = await add(headers);
    assert.equal(response.status, 403, JSON.stringify(headers));
    assert.equal(response.body, "cross-origin request refused");
  }
  assert.equal(await count("allowed_players", id), 0);
  for (const admin of [true, false]) {
    const out = await api("POST", "/auth/logout", { admin, session, headers: { Origin: "https://evil.example" } });
    assert.equal(out.status, 403);
  }
  assert.equal(await inside(session, true), 200);
  assert.equal((await add({ Origin: adminBase, "Sec-Fetch-Site": "same-origin" })).status, 200);
  assert.equal(await count("allowed_players", id), 1);
});
