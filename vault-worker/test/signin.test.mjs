// Passkeys, recovery codes, adding Discord, and the upgrade to all of it.
import assert from "node:assert/strict";
import { createHash, randomInt, randomUUID } from "node:crypto";
import { before, test } from "node:test";
import { authenticator } from "./authenticator.mjs";
import { adminBase, api, base, makeAdmin, makePlayer, makeSession, one, sql } from "./harness.mjs";

const origin = new URL(base).origin;
const adminOrigin = new URL(adminBase).origin;
const rp = new URL(base).hostname;
const newDiscordId = () => String(randomInt(1e14, 2e14));
const sha256 = (value) => createHash("sha256").update(value).digest("hex");
/** Sign-ins are limited by address, so each request here has one of its own. */
const from = (headers = {}) => ({ "CF-Connecting-IP": `test-${randomUUID()}`, ...headers });
const post = (path, body, options = {}) => api("POST", path, { body, ...options, headers: from(options.headers) });
const sessionOf = (response) => /^session=([0-9a-f]{64});/m.exec(response.headers.getSetCookie().join("\n"))?.[1];

function expect(response, status, body) {
  assert.equal(response.status, status, JSON.stringify(response.body));
  if (body !== undefined) assert.deepEqual(response.body, body);
  return response;
}

let admin;
before(async () => {
  admin = await makeAdmin();
});
const manage = (method, path, body) => api(method, path, { admin: true, session: admin.session, body });
const players = async () => (await manage("GET", "/admin/players")).body;

async function signUp(username = "Pat", key = authenticator()) {
  const options = expect(await post("/auth/passkey/register/start", { username }), 200).body;
  assert.equal(options.rpId, rp);
  const done = expect(await post("/auth/passkey/register/finish", key.create(options, origin)), 200).body;
  return { key, accountId: done.accountId, codes: done.recoveryCodes };
}

async function signIn(key, { asAdmin = false, ...answer } = {}) {
  const options = expect(await post("/auth/passkey/login/start", undefined, { admin: asAdmin }), 200).body;
  return post("/auth/passkey/login/finish", key.get(options, asAdmin ? adminOrigin : origin, answer), { admin: asAdmin });
}

async function approved(username) {
  const account = await signUp(username);
  expect(await manage("POST", "/admin/players", { accountId: account.accountId }), 200);
  return account;
}

const me = (session) => api("GET", "/api/players/me", { session });
const methods = async (session) => expect(await api("GET", "/api/players/me/sign-in", { session }), 200).body;

async function addPasskey(session, key = authenticator(), name = "Laptop") {
  const options = expect(await post("/api/players/me/passkeys/start", undefined, { session }), 200).body;
  const response = await post("/api/players/me/passkeys", { ...key.create(options, origin), name }, { session });
  return { key, options, response };
}

test("a new passkey account waits for an administrator", async () => {
  const { key, accountId, codes } = await signUp("Robin");
  assert.equal(codes.length, 8);
  for (const code of codes) assert.match(code, /^([2-9a-km-np-z]{4}-){3}[2-9a-km-np-z]{4}$/);

  const waiting = expect(await signIn(key), 403, { pending: true, accountId });
  assert.equal(sessionOf(waiting), undefined);
  assert.equal(await one("SELECT COUNT(*) AS n FROM players WHERE id = ?", accountId).then((r) => r.n), 0);
  const request = (await players()).requests.find((r) => r.accountId === accountId);
  assert.deepEqual([request.username, request.discordId], ["Robin", null]);

  expect(await manage("POST", "/admin/players", { accountId }), 200);
  const session = sessionOf(expect(await signIn(key), 200));
  expect(await me(session), 200, { id: accountId, username: "Robin" });
  expect(await api("GET", "/api/players/me/wallet", { session }), 200, { balance: 0 });
  const listed = (await players()).players.find((p) => p.accountId === accountId);
  assert.deepEqual([listed.discordId, listed.passkeys, listed.admin], [null, 1, false]);
  assert.equal((await players()).requests.find((r) => r.accountId === accountId), undefined);
  const log = (await manage("GET", "/admin/log")).body[0];
  assert.deepEqual([log.action, log.detail, log.adminAccountId], ["Allowed a player", `account ${accountId}`, admin.id]);
});

test("a recovery code works once, however it is typed, and only when the account is in", async () => {
  const { accountId, codes } = await signUp("Sam");
  expect(await post("/auth/recovery", { code: codes[0] }), 403, { pending: true, accountId });
  expect(await manage("POST", "/admin/players", { accountId }), 200);
  const typed = ` ${codes[0].toUpperCase().replaceAll("-", " ")} `;
  const response = expect(await post("/auth/recovery", { code: typed }), 200, { recoveryCodesLeft: 7 });
  expect(await me(sessionOf(response)), 200);
  expect(await post("/auth/recovery", { code: codes[0] }), 400, "that recovery code is not valid");
  expect(await post("/auth/recovery", { code: "nonsense" }), 400, "that recovery code is not valid");
});

test("dismissing a new account drops its passkey and codes", async () => {
  const { key, accountId, codes } = await signUp("Stranger");
  expect(await manage("DELETE", `/admin/access-requests/${accountId}`), 200);
  expect(await signIn(key), 400, "this vault does not know that passkey");
  expect(await post("/auth/recovery", { code: codes[0] }), 400, "that recovery code is not valid");
  expect(await manage("POST", "/admin/players", { accountId }), 404, "that request is gone");
});

test("a removed passkey account is shut out and asks again", async () => {
  const { key, accountId } = await approved("Alex");
  const session = sessionOf(await signIn(key));
  expect(await manage("DELETE", `/admin/players/${accountId}`), 200);
  expect(await me(session), 401);
  expect(await signIn(key), 403, { pending: true, accountId });
  assert.ok((await players()).requests.some((r) => r.accountId === accountId));
  expect(await manage("POST", "/admin/players", { accountId }), 200);
  expect(await signIn(key), 200);
});

test("a suspended account is refused however it signs in, until it is lifted", async () => {
  const { key, accountId, codes } = await approved("Vic");
  const session = sessionOf(await signIn(key));
  expect(await manage("POST", `/admin/accounts/${accountId}/suspend`, { reason: "" }), 200);
  expect(await me(session), 401);
  expect(await signIn(key), 403, { pending: true, accountId });
  expect(await post("/auth/recovery", { code: codes[0] }), 403, { pending: true, accountId });
  assert.equal((await players()).requests.find((r) => r.accountId === accountId), undefined);
  assert.equal((await players()).players.find((p) => p.accountId === accountId).suspended, true);
  expect(await manage("POST", `/admin/accounts/${accountId}/lift`), 200);
  expect(await post("/auth/recovery", { code: codes[0] }), 200);
});

test("an answer that does not check out signs nobody in", async () => {
  const { key } = await approved("Kim");
  const start = async () => (await post("/auth/passkey/login/start")).body;
  const finish = async (answer) => {
    const response = await post("/auth/passkey/login/finish", answer);
    assert.equal(response.status, 400, JSON.stringify(response.body));
    assert.equal(sessionOf(response), undefined);
  };
  await finish(key.get(await start(), "https://evil.example"));
  await finish(key.get({ ...(await start()), rpId: "evil.example" }, origin));
  await finish(key.get(await start(), origin, { flags: 0x01 }));
  await finish(key.get(await start(), origin, { type: "webauthn.create" }));
  await finish(key.get({ challenge: "bm90LW91cnM", rpId: rp }, origin));
  const other = authenticator().get(await start(), origin);
  await finish({ ...key.get(await start(), origin), signature: other.signature });
  await finish({ ...other, id: key.id });
  // A challenge is used once.
  const options = await start();
  expect(await post("/auth/passkey/login/finish", key.get(options, origin)), 200);
  await finish(key.get(options, origin));
  // A counter that stops rising means a copy.
  expect(await signIn(key, { count: 5 }), 200);
  expect(await signIn(key, { count: 5 }), 400);
});

test("a sign-up that does not check out makes nothing", async () => {
  const before = (await one("SELECT COUNT(*) AS n FROM account_requests")).n;
  expect(await post("/auth/passkey/register/start", { username: " " }), 400);
  expect(await post("/auth/passkey/register/start", { username: "x".repeat(65) }), 400, "that name can't be used");
  const key = authenticator();
  const start = async () => (await post("/auth/passkey/register/start", { username: "Lee" })).body;
  for (const answer of [
    key.create(await start(), adminOrigin),
    key.create(await start(), origin, { flags: 0x41 }),
    { ...key.create(await start(), origin), publicKey: "AAAA" },
    { ...key.create(await start(), origin), publicKeyAlgorithm: -8 },
    { ...key.create(await start(), origin), id: authenticator().id },
  ]) {
    expect(await post("/auth/passkey/register/finish", answer), 400);
  }
  assert.equal((await one("SELECT COUNT(*) AS n FROM account_requests")).n, before);
});

test("a Discord account adds passkeys and signs in with them", async () => {
  const player = await makePlayer();
  const session = await makeSession(player.id);
  assert.deepEqual(await methods(session), { discord: true, passkeys: [], recoveryCodesLeft: 0, recentSignIn: true });
  const first = await addPasskey(session);
  assert.equal(expect(first.response, 200).body.recoveryCodes.length, 8);
  const second = await addPasskey(session, authenticator(), "Phone");
  expect(second.response, 200, { recoveryCodes: [] });
  assert.deepEqual(second.options.exclude, [first.key.id]);
  const listed = await methods(session);
  assert.deepEqual(listed.passkeys.map((k) => [k.name, k.domain]).sort(), [["Laptop", rp], ["Phone", rp]]);
  expect(await me(sessionOf(expect(await signIn(first.key), 200))), 200);
  expect((await addPasskey(session, first.key)).response, 409, "that passkey is already in use");

  // Removing one signs the other browsers out.
  const elsewhere = await makeSession(player.id);
  for (const { key } of [first, second]) expect(await api("DELETE", `/api/players/me/passkeys/${key.id}`, { session }), 200);
  expect(await me(elsewhere), 401);
  expect(await me(session), 200);
  expect(await signIn(first.key), 400, "this vault does not know that passkey");
});

test("an account keeps its last way in, and nobody else can remove it", async () => {
  const { key } = await approved("Jo");
  const session = sessionOf(await signIn(key));
  expect(
    await api("DELETE", `/api/players/me/passkeys/${key.id}`, { session }),
    400,
    "this is your only way to sign in: add another passkey or Discord first",
  );
  const stranger = await makeSession((await makePlayer()).id);
  expect(await api("DELETE", `/api/players/me/passkeys/${key.id}`, { session: stranger }), 404, "that passkey is gone");
  expect(await signIn(key), 200);
});

test("new recovery codes replace the old ones", async () => {
  const { key, codes } = await approved("Max");
  const session = sessionOf(await signIn(key));
  const fresh = expect(await post("/api/players/me/recovery-codes", undefined, { session }), 200).body.recoveryCodes;
  assert.equal(fresh.length, 8);
  expect(await post("/auth/recovery", { code: codes[0] }), 400);
  expect(await post("/auth/recovery", { code: fresh[0] }), 200);
});

test("changing how an account signs in takes a sign-in from the last ten minutes", async () => {
  const { key, codes } = await approved("Ash");
  const player = await makePlayer();
  const changes = ["/api/players/me/passkeys/start", "/api/players/me/recovery-codes"];
  const older = await makeSession(player.id, { signedIn: "-11 minutes" });
  // As a session from before the upgrade is: no time of sign-in at all.
  const unknown = await makeSession(player.id);
  await sql(["UPDATE web_sessions SET signed_in_at = NULL WHERE player_id = ? AND token_hash = ?", player.id, sha256(unknown)]);
  for (const session of [older, unknown]) {
    assert.equal((await methods(session)).recentSignIn, false);
    for (const path of changes) {
      expect(await post(path, undefined, { session }), 403, "sign in again first, then change how you sign in");
    }
    expect(await me(session), 200);
  }
  assert.equal((await methods(older)).recoveryCodesLeft, 0);
  // Adding Discord, which only an account without it can do.
  const stale = await makeSession((await approved("Eli")).accountId, { signedIn: "-11 minutes" });
  expect(await post("/auth/discord/link", undefined, { session: stale }), 403, "sign in again first, then change how you sign in");

  const recent = await makeSession(player.id, { signedIn: "-9 minutes" });
  expect((await addPasskey(recent)).response, 200);

  // Signing in again is what gets an old session through.
  const session = sessionOf(await signIn(key));
  await sql(["UPDATE web_sessions SET signed_in_at = datetime('now', '-1 hour') WHERE token_hash = ?", sha256(session)]);
  expect(await post("/api/players/me/recovery-codes", undefined, { session }), 403);
  const again = sessionOf(await post("/auth/recovery", { code: codes[0] }));
  expect(await post("/api/players/me/recovery-codes", undefined, { session: again }), 200);

  const discordId = newDiscordId();
  await sql(["UPDATE players SET discord_id = ? WHERE id = ?", discordId, player.id], ["INSERT INTO allowed_players (discord_id) VALUES (?)", discordId]);
  const login = await api("GET", "/auth/discord/login");
  const state = new URL(login.headers.get("location")).searchParams.get("state");
  const back = await api("GET", `/auth/discord/callback?${new URLSearchParams({ code: discordId, state })}`, {
    session: older,
    headers: from({ Cookie: `oauth_state=${state}` }),
  });
  assert.equal((await methods(sessionOf(expect(back, 302)))).recentSignIn, true);
});

test("removing a passkey takes a recent sign-in", async () => {
  const player = await makePlayer();
  const stale = await makeSession(player.id, { signedIn: "-1 hour" });
  expect(await api("DELETE", "/api/players/me/passkeys/any", { session: stale }), 403, "sign in again first, then change how you sign in");
});

test("managing sign-ins takes a dashboard session", async () => {
  const player = await makePlayer();
  for (const [method, path] of [
    ["GET", "/api/players/me/sign-in"],
    ["POST", "/api/players/me/passkeys/start"],
    ["POST", "/api/players/me/passkeys"],
    ["DELETE", "/api/players/me/passkeys/x"],
    ["DELETE", "/api/players/me/discord"],
    ["POST", "/api/players/me/recovery-codes"],
  ]) {
    expect(await api(method, path), 401);
    expect(await api(method, path, { token: player.token }), 401);
  }
  expect(await post("/auth/discord/link"), 401, "unauthorized");
});

// Adding Discord. In test/run.mjs the code sent to the callback is the Discord ID.

async function addDiscord(session, discordId, { callbackSession = session } = {}) {
  const started = expect(await post("/auth/discord/link", undefined, { session }), 200);
  const state = new URL(started.body.url).searchParams.get("state");
  const cookie = /oauth_state=([^;]+)/.exec(started.headers.getSetCookie().join("\n"))[1];
  assert.equal(cookie, state);
  return api("GET", `/auth/discord/callback?${new URLSearchParams({ code: discordId, state })}`, {
    session: callbackSession,
    headers: from({ Cookie: `oauth_state=${state}` }),
  });
}

test("a passkey account adds Discord and signs in with either", async () => {
  const { key, accountId } = await approved("Dana");
  const session = sessionOf(await signIn(key));
  const discordId = newDiscordId();
  const response = expect(await addDiscord(session, discordId), 302);
  assert.equal(response.headers.get("location"), "/");
  assert.equal(sessionOf(response), undefined);
  assert.equal((await methods(session)).discord, true);
  expect(await me(session), 200, { id: accountId, username: `user-${discordId}` });
  expect(await post("/auth/discord/link", undefined, { session }), 400, "this account already signs in with Discord");

  const login = await api("GET", "/auth/discord/login");
  const state = new URL(login.headers.get("location")).searchParams.get("state");
  const back = await api("GET", `/auth/discord/callback?${new URLSearchParams({ code: discordId, state })}`, {
    headers: from({ Cookie: `oauth_state=${state}` }),
  });
  expect(await me(sessionOf(expect(back, 302))), 200, { id: accountId, username: `user-${discordId}` });
});

test("a Discord account with a vault of its own cannot be added to another", async () => {
  const { key } = await approved("Noa");
  const session = sessionOf(await signIn(key));
  const taken = await makePlayer();
  const discordId = newDiscordId();
  await sql(["UPDATE players SET discord_id = ? WHERE id = ?", discordId, taken.id]);
  const response = await addDiscord(session, discordId);
  assert.equal(response.status, 409);
  assert.match(response.body, /already has a vault/);
  assert.equal((await methods(session)).discord, false);
});

test("adding Discord needs the session that started it", async () => {
  const { key } = await approved("Ari");
  const session = sessionOf(await signIn(key));
  const other = await makeSession((await makePlayer()).id);
  const discordId = newDiscordId();
  for (const callbackSession of [null, other]) {
    const response = await addDiscord(session, discordId, { callbackSession });
    assert.equal(response.status, 400);
    assert.equal(sessionOf(response), undefined);
  }
  assert.equal((await one("SELECT COUNT(*) AS n FROM players WHERE discord_id = ?", discordId)).n, 0);
});

// The admin site.

const unlink = (session) => api("DELETE", "/api/players/me/discord", { session });

test("a player with a passkey unlinks Discord and keeps their vault", async () => {
  const player = await makePlayer();
  const discordId = newDiscordId();
  await sql(
    ["UPDATE players SET discord_id = ?, avatar_url = 'https://cdn.discordapp.com/a.png', allowed_at = NULL WHERE id = ?", discordId, player.id],
    ["INSERT INTO allowed_players (discord_id) VALUES (?)", discordId],
  );
  const session = await makeSession(player.id);
  const { username } = (await me(session)).body;
  expect(await unlink(session), 400, "add a passkey first, or you would have no way to sign in");

  const { key } = await addPasskey(session);
  // One made for an address this vault no longer has does not count.
  await sql(["UPDATE passkeys SET rp_id = 'old.example' WHERE account_id = ?", player.id]);
  expect(await unlink(session), 400, "add a passkey first, or you would have no way to sign in");
  await sql(["UPDATE passkeys SET rp_id = ? WHERE account_id = ?", rp, player.id]);
  expect(await unlink(await makeSession(player.id, { signedIn: "-11 minutes" })), 403, "sign in again first, then change how you sign in");

  const elsewhere = await makeSession(player.id);
  expect(await unlink(session), 200);
  assert.equal((await methods(session)).discord, false);
  // Approved by Discord ID before, approved as an account now; the name stays.
  expect(await me(session), 200, { id: player.id, username });
  expect(await me(elsewhere), 401);
  assert.equal(await one("SELECT 1 AS one FROM allowed_players WHERE discord_id = ?", discordId), undefined);
  expect(await me(sessionOf(await signIn(key))), 200, { id: player.id, username });
  expect(await unlink(session), 400, "this account does not sign in with Discord");
});

test("an administrator named only by Discord ID cannot unlink it", async () => {
  const admin = await makeAdmin();
  await addPasskey(admin.session);
  expect(
    await unlink(admin.session),
    400,
    `you are an administrator by your Discord ID: add ${admin.id} to ADMIN_PLAYER_IDS first`,
  );
  assert.equal((await methods(admin.session)).discord, true);
});

test("an administrator named by account ID signs in to the admin site with a passkey", async () => {
  const key = authenticator();
  const made = await signUp("Root", key);
  // Stands for the operator copying the account ID into ADMIN_PLAYER_IDS.
  await sql(
    ["DELETE FROM players WHERE id = 'test-passkey-admin'"],
    ["UPDATE account_requests SET account_id = 'test-passkey-admin' WHERE account_id = ?", made.accountId],
    ["UPDATE passkeys SET account_id = 'test-passkey-admin' WHERE account_id = ?", made.accountId],
  );
  const session = sessionOf(expect(await signIn(key, { asAdmin: true }), 200));
  expect(await api("GET", "/admin/players", { admin: true, session }), 200);
  expect(await api("POST", "/admin/players", { admin: true, session, body: { discordId: newDiscordId() } }), 200);
  const log = (await manage("GET", "/admin/log")).body[0];
  assert.deepEqual([log.adminAccountId, log.adminUsername, log.adminDiscordId], ["test-passkey-admin", "Root", null]);
  expect(
    await manage("DELETE", "/admin/players/test-passkey-admin"),
    400,
    "an administrator cannot be removed here: take them out of ADMIN_DISCORD_IDS or ADMIN_PLAYER_IDS first",
  );
});

test("an administrator named by account ID keeps their passkey however late the first sign-in is", async () => {
  const key = authenticator();
  const made = await signUp("Late", key);
  await sql(
    ["UPDATE account_requests SET account_id = 'test-late-admin', last_attempt_at = datetime('now', '-31 days') WHERE account_id = ?", made.accountId],
    ["UPDATE passkeys SET account_id = 'test-late-admin' WHERE account_id = ?", made.accountId],
    ["UPDATE recovery_codes SET account_id = 'test-late-admin' WHERE account_id = ?", made.accountId],
  );
  // Anybody's sign-up clears old requests.
  await signUp("Passerby");
  const session = sessionOf(expect(await signIn(key, { asAdmin: true }), 200));
  assert.equal((await methods(sessionOf(expect(await signIn(key), 200)))).recoveryCodesLeft, 8);
  expect(await api("GET", "/admin/players", { admin: true, session }), 200);
  assert.equal((await one("SELECT username FROM players WHERE id = 'test-late-admin'")).username, "Late");
});

test("each site takes a passkey answer only from itself", async () => {
  const { key } = await approved("Uri");
  const options = (await post("/auth/passkey/login/start")).body;
  expect(await post("/auth/passkey/login/finish", key.get(options, adminOrigin)), 400, "that passkey was used on another site");
  expect(await post("/auth/passkey/register/start", { username: "x" }, { admin: true }), 404);
});

test("the player site lists the addresses that may use its passkeys", async () => {
  expect(await api("GET", "/.well-known/webauthn"), 200, { origins: [origin, adminOrigin] });
});

test("another site cannot start or finish a sign-in", async () => {
  for (const path of ["/auth/passkey/login/start", "/auth/passkey/register/start", "/auth/recovery", "/auth/discord/link"]) {
    expect(await post(path, {}, { headers: { Origin: "https://evil.example" } }), 403, "cross-origin request refused");
  }
});

test("new accounts are limited by address", async () => {
  const headers = { "CF-Connecting-IP": "203.0.113.77" };
  const statuses = [];
  for (let i = 0; i < 6; i++) {
    const key = authenticator();
    const options = (await post("/auth/passkey/register/start", { username: "Bot" })).body;
    const response = await api("POST", "/auth/passkey/register/finish", { body: key.create(options, origin), headers });
    statuses.push(response.status);
  }
  assert.deepEqual(statuses, [200, 200, 200, 200, 200, 429]);
});

// The upgrade, on the object's own SQLite with foreign keys on.

test("an existing vault keeps its players, their things and its log", async () => {
  const response = await fetch(base + "/__test/upgrade", {
    method: "POST",
    body: JSON.stringify({
      from: 19,
      seed: [
        ["INSERT INTO players (id, discord_id, username) VALUES ('p1', '111', 'a'), ('p2', '222', 'b')"],
        ["INSERT INTO allowed_players (discord_id) VALUES ('111')"],
        ["INSERT INTO wallets (player_id, balance) VALUES ('p1', 5)"],
        ["INSERT INTO suspensions (player_id) VALUES ('p2')"],
        ["INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, origin_game, origin_item_id) VALUES ('i', 'p1', 'c', 's', 1, 'g', 'x')"],
        ["INSERT INTO web_sessions (token_hash, player_id, expires_at) VALUES ('t', 'p1', '2999-01-01')"],
        ["INSERT INTO admin_log (admin_discord_id, action) VALUES ('111', 'did'), ('999', 'old')"],
      ],
      queries: [
        ["SELECT id, discord_id, username, allowed_at IS NOT NULL AS allowed FROM players ORDER BY id"],
        ["SELECT w.balance, i.id FROM wallets w JOIN canonical_items i ON i.owner_id = w.player_id"],
        ["SELECT admin_player_id, admin_discord_id, action FROM admin_log ORDER BY id"],
        ["PRAGMA foreign_key_check"],
      ],
    }),
  });
  assert.equal(response.status, 200, await response.clone().text());
  assert.deepEqual((await response.json()).results, [
    [
      { id: "p1", discord_id: "111", username: "a", allowed: 1 },
      { id: "p2", discord_id: "222", username: "b", allowed: 0 },
    ],
    [{ balance: 5, id: "i" }],
    [
      { admin_player_id: "p1", admin_discord_id: "111", action: "did" },
      { admin_player_id: null, admin_discord_id: "999", action: "old" },
    ],
    [],
  ]);
});

// Backups (src/routes/backup.ts). Last, because a restore signs everyone out.

test("a passkey-only administrator backs up and restores, and passkeys come back with the file", async () => {
  const key = authenticator();
  const made = await signUp("Keeper", key);
  await sql(
    ["DELETE FROM passkeys WHERE account_id = 'test-passkey-admin'"],
    ["DELETE FROM recovery_codes WHERE account_id = 'test-passkey-admin'"],
    ["UPDATE account_requests SET account_id = 'test-passkey-admin' WHERE account_id = ?", made.accountId],
    ["UPDATE passkeys SET account_id = 'test-passkey-admin' WHERE account_id = ?", made.accountId],
    ["UPDATE recovery_codes SET account_id = 'test-passkey-admin' WHERE account_id = ?", made.accountId],
  );
  const asKeeper = async () => sessionOf(expect(await signIn(key, { asAdmin: true }), 200));
  // The shop tests leave prices past 2^53, which a JSON file rounds together. No vault can be given one.
  await sql(["DELETE FROM shop_listings WHERE buy_price > 9007199254740991"]);
  const session = await asKeeper();
  const logged = async (who) => (await api("GET", "/admin/log", { admin: true, session: who })).body[0];

  const backup = expect(await api("GET", "/admin/backup", { admin: true, session }), 200).body;
  assert.equal((await logged(session)).action, "Downloaded a backup");
  assert.equal((await logged(session)).adminAccountId, "test-passkey-admin");
  for (const table of ["passkeys", "recovery_codes", "account_requests"]) assert.ok(backup.tables[table], table);
  assert.equal(backup.tables.auth_challenges, undefined);

  await sql(["DELETE FROM passkeys"], ["DELETE FROM recovery_codes"]);
  expect(await api("POST", "/admin/restore?replace=yes", { admin: true, session, body: backup }), 200);
  const again = await asKeeper();
  const entry = await logged(again);
  assert.deepEqual([entry.action, entry.adminAccountId, entry.adminDiscordId], ["Restored a backup", "test-passkey-admin", null]);
  expect(await post("/auth/recovery", { code: made.codes[0] }), 200);
});
