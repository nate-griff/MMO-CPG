// Passkeys and recovery codes: making an account, signing in, and managing the
// ways an account signs in. Discord's own round trip is in src/discord.ts.
import { randomBytes } from "node:crypto";
import { admit, clearOldRequests, requestAccess, type Admission } from "../accounts";
import { cookie, requireRecentSignIn, signedInRecently } from "../auth";
import { sessionCookie } from "../cookies";
import { adminAccountIds, baseUrl, isAdmin, rpId, type Surface } from "../env";
import { sha256Hex } from "../hash";
import { empty, field, HttpError, invalidBody, isInteger, isString, json, readObject } from "../http";
import type { PlayerRow } from "../model";
import type { Ctx, Route } from "../router";
import { rfc3339, sqlTime } from "../time";
import { algorithms, checkPublicKey, checkSignature, readAuthenticatorData, readClientData } from "../webauthn";
import { validDisplayName } from "./link";

const challengeMs = 5 * 60_000;
export const maxPasskeys = 10;
const recoveryCodeCount = 8;
/** 32 symbols, without the ones that are read as each other. */
const alphabet = "23456789abcdefghjkmnpqrstuvwxyz";

const tooMany = () => new HttpError(429, "too many requests");
const address = (ctx: Ctx) => ctx.request.headers.get("CF-Connecting-IP") ?? "";

/** A one-use challenge for the browser to sign. */
function newChallenge(ctx: Ctx, purpose: string, accountId: string | null = null, username: string | null = null): string {
  const challenge = randomBytes(32).toString("base64url");
  ctx.db.run("DELETE FROM auth_challenges WHERE expires_at <= ?", sqlTime());
  ctx.db.run(
    "INSERT INTO auth_challenges (challenge_hash, purpose, account_id, username, expires_at) VALUES (?, ?, ?, ?, ?)",
    sha256Hex(challenge),
    purpose,
    accountId,
    username,
    sqlTime(Date.now() + challengeMs),
  );
  return challenge;
}

/** Call inside a transaction: a refusal later in it leaves the challenge unused. */
function takeChallenge(ctx: Ctx, challenge: string, purpose: string): { account_id: string | null; username: string | null } {
  const found = ctx.db.first<{ account_id: string | null; username: string | null }>(
    "DELETE FROM auth_challenges WHERE challenge_hash = ? AND purpose = ? AND expires_at > ? RETURNING account_id, username",
    sha256Hex(challenge),
    purpose,
    sqlTime(),
  );
  if (!found) throw new HttpError(400, "that took too long, so try again");
  return found;
}

const origin = (ctx: Ctx) => new URL(baseUrl(ctx.env, ctx.surface)).origin;

const required = (body: Record<string, unknown>, name: string) => {
  const value = field(body, name, isString);
  if (!value) throw invalidBody();
  return value;
};

interface NewPasskey {
  credentialId: string;
  clientData: string;
  authenticatorData: string;
  publicKey: string;
  algorithm: number;
}

async function readNewPasskey(ctx: Ctx): Promise<NewPasskey & { body: Record<string, unknown> }> {
  const body = await readObject(ctx.request);
  const algorithm = field(body, "publicKeyAlgorithm", isInteger);
  if (algorithm === undefined || !algorithms.includes(algorithm)) throw new HttpError(400, "this kind of passkey is not supported");
  return {
    body,
    algorithm,
    credentialId: required(body, "id"),
    clientData: required(body, "clientDataJSON"),
    authenticatorData: required(body, "authenticatorData"),
    publicKey: required(body, "publicKey"),
  };
}

/** Checks a new passkey and stores it for the account its challenge was made for. */
function savePasskey(ctx: Ctx, key: NewPasskey, accountId: string, name: string): void {
  const data = readAuthenticatorData(key.authenticatorData, rpId(ctx.env));
  if (data.credentialId !== key.credentialId) throw new HttpError(400, "that passkey answer could not be checked");
  checkPublicKey(key.publicKey, key.algorithm);
  if (ctx.db.first("SELECT 1 AS one FROM passkeys WHERE credential_id = ?", key.credentialId)) {
    throw new HttpError(409, "that passkey is already in use");
  }
  ctx.db.run(
    `INSERT INTO passkeys (credential_id, account_id, rp_id, public_key, algorithm, sign_count, name)
     VALUES (?, ?, ?, ?, ?, ?, ?)`,
    key.credentialId,
    accountId,
    rpId(ctx.env),
    key.publicKey,
    key.algorithm,
    data.signCount,
    name,
  );
}

/** Replaces the account's codes. The text is returned once and only its hash kept. */
function newRecoveryCodes(ctx: Ctx, accountId: string): string[] {
  ctx.db.run("DELETE FROM recovery_codes WHERE account_id = ?", accountId);
  return Array.from({ length: recoveryCodeCount }, () => {
    // 16 symbols of 5 bits or so: far past guessing.
    let code = "";
    while (code.length < 16) {
      const byte = randomBytes(1)[0]!;
      // Bytes past the last whole run of the alphabet would favour its start.
      if (byte < 256 - (256 % alphabet.length)) code += alphabet[byte % alphabet.length];
    }
    ctx.db.run("INSERT INTO recovery_codes (code_hash, account_id) VALUES (?, ?)", sha256Hex(code), accountId);
    return code.match(/.{4}/g)!.join("-");
  });
}

const userHandle = (accountId: string) => Buffer.from(accountId).toString("base64url");

// A new account.

async function startSignUp(ctx: Ctx): Promise<Response> {
  if (!ctx.limiters.signIn.allow(address(ctx))) throw tooMany();
  const username = required(await readObject(ctx.request), "username").trim();
  if (!validDisplayName(username)) throw new HttpError(400, "that name can't be used");
  const accountId = crypto.randomUUID();
  return ctx.tx(() =>
    json({
      challenge: newChallenge(ctx, "sign-up", accountId, username),
      rpId: rpId(ctx.env),
      userId: userHandle(accountId),
      username,
    }),
  );
}

/** The account waits for an administrator. Its recovery codes are shown now or never. */
async function finishSignUp(ctx: Ctx): Promise<Response> {
  const key = await readNewPasskey(ctx);
  if (!ctx.limiters.signUp.allow(address(ctx))) throw tooMany();
  return ctx.tx(() => {
    clearOldRequests(ctx.db, ctx.env);
    const challenge = readClientData(key.clientData, "webauthn.create", origin(ctx));
    const { account_id: accountId, username } = takeChallenge(ctx, challenge, "sign-up");
    if (!requestAccess(ctx.db, accountId!, username!)) {
      throw new HttpError(503, "too many accounts are waiting for approval: ask the person who runs this vault");
    }
    savePasskey(ctx, key, accountId!, "Passkey");
    console.log(`new account waits for approval: ${accountId}`);
    return json({ accountId, recoveryCodes: newRecoveryCodes(ctx, accountId!) });
  });
}

// Signing in.

/** The session cookie, or word that an administrator has to approve the account first. */
function answer(ctx: Ctx, admission: Admission, extra: Record<string, unknown> = {}): Response {
  if ("pending" in admission) return json(admission, 403);
  return json(extra, 200, { "Set-Cookie": sessionCookie(ctx.env, ctx.surface, admission.token) });
}

function startSignIn(ctx: Ctx): Response {
  if (!ctx.limiters.signIn.allow(address(ctx))) throw tooMany();
  // No list of credentials: the browser offers the passkeys it has for this site.
  return ctx.tx(() => json({ challenge: newChallenge(ctx, "sign-in"), rpId: rpId(ctx.env) }));
}

interface PasskeyRow {
  account_id: string;
  rp_id: string;
  public_key: string;
  algorithm: number;
  sign_count: number;
}

async function finishSignIn(ctx: Ctx): Promise<Response> {
  const body = await readObject(ctx.request);
  const id = required(body, "id");
  const clientData = required(body, "clientDataJSON");
  const authenticatorData = required(body, "authenticatorData");
  const signature = required(body, "signature");
  return ctx.tx(() => {
    takeChallenge(ctx, readClientData(clientData, "webauthn.get", origin(ctx)), "sign-in");
    const key = ctx.db.first<PasskeyRow>("SELECT * FROM passkeys WHERE credential_id = ?", id);
    if (!key) throw new HttpError(400, "this vault does not know that passkey");
    // The address the passkey was made for, which may not be the current one.
    const data = readAuthenticatorData(authenticatorData, key.rp_id);
    checkSignature(key, authenticatorData, clientData, signature);
    // A count that fails to rise means a copy of the key is in use. Synced passkeys send 0 every time.
    if (key.sign_count > 0 && data.signCount <= key.sign_count) throw new HttpError(400, "that passkey answer could not be checked");
    ctx.db.run(
      "UPDATE passkeys SET sign_count = ?, last_used_at = CURRENT_TIMESTAMP WHERE credential_id = ?",
      data.signCount,
      id,
    );
    return answer(ctx, admit(ctx.db, ctx.env, key.account_id, cookie(ctx.request, "session")));
  });
}

const codesLeft = (ctx: Ctx, accountId: string) =>
  ctx.db.first<{ n: number }>("SELECT COUNT(*) AS n FROM recovery_codes WHERE account_id = ? AND used_at IS NULL", accountId)!.n;

async function recover(ctx: Ctx): Promise<Response> {
  if (!ctx.limiters.signIn.allow(address(ctx))) throw tooMany();
  const code = required(await readObject(ctx.request), "code").toLowerCase().replace(/[^a-z0-9]/g, "");
  return ctx.tx(() => {
    const hash = sha256Hex(code);
    const found = ctx.db.first<{ account_id: string }>(
      "SELECT account_id FROM recovery_codes WHERE code_hash = ? AND used_at IS NULL",
      hash,
    );
    if (!found) throw new HttpError(400, "that recovery code is not valid");
    const admission = admit(ctx.db, ctx.env, found.account_id, cookie(ctx.request, "session"));
    // A code that got nobody in is not used up.
    if ("token" in admission) ctx.db.run("UPDATE recovery_codes SET used_at = CURRENT_TIMESTAMP WHERE code_hash = ?", hash);
    return answer(ctx, admission, { recoveryCodesLeft: codesLeft(ctx, found.account_id) });
  });
}

// The signed-in player's own ways in.

const me = (ctx: Ctx) => ctx.db.first<PlayerRow>("SELECT * FROM players WHERE id = ?", ctx.caller!.playerId)!;

function methods(ctx: Ctx): Response {
  const player = me(ctx);
  return json({
    discord: player.discord_id !== null,
    passkeys: ctx.db
      .all<{ credential_id: string; name: string; rp_id: string; created_at: string; last_used_at: string | null }>(
        "SELECT * FROM passkeys WHERE account_id = ? ORDER BY created_at, credential_id",
        player.id,
      )
      .map((row) => ({
        id: row.credential_id,
        name: row.name,
        domain: row.rp_id,
        createdAt: rfc3339(row.created_at),
        lastUsedAt: row.last_used_at === null ? null : rfc3339(row.last_used_at),
      })),
    recoveryCodesLeft: codesLeft(ctx, player.id),
    // Whether this session may add a way in or make new codes without signing in again.
    recentSignIn: signedInRecently(ctx.db, cookie(ctx.request, "session")),
  });
}

/** The challenge made here is what finishing needs, so the check is made once, here. */
function startAdd(ctx: Ctx): Response {
  requireRecentSignIn(ctx.db, cookie(ctx.request, "session"));
  const player = me(ctx);
  return ctx.tx(() => {
    const keys = ctx.db.all<{ credential_id: string }>(
      "SELECT credential_id FROM passkeys WHERE account_id = ? AND rp_id = ?",
      player.id,
      rpId(ctx.env),
    );
    return json({
      challenge: newChallenge(ctx, "add", player.id),
      rpId: rpId(ctx.env),
      userId: userHandle(player.id),
      username: player.username,
      // So that a device that already has one does not make a second.
      exclude: keys.map((key) => key.credential_id),
    });
  });
}

/** The first passkey of an account comes with recovery codes. */
async function finishAdd(ctx: Ctx): Promise<Response> {
  const key = await readNewPasskey(ctx);
  const name = (field(key.body, "name", isString) ?? "").trim() || "Passkey";
  if (!validDisplayName(name)) throw new HttpError(400, "that name can't be used");
  const playerId = ctx.caller!.playerId;
  return ctx.tx(() => {
    const challenge = readClientData(key.clientData, "webauthn.create", origin(ctx));
    if (takeChallenge(ctx, challenge, "add").account_id !== playerId) throw new HttpError(400, "that took too long, so try again");
    if (ctx.db.first<{ n: number }>("SELECT COUNT(*) AS n FROM passkeys WHERE account_id = ?", playerId)!.n >= maxPasskeys) {
      throw new HttpError(400, `an account can have ${maxPasskeys} passkeys: remove one first`);
    }
    savePasskey(ctx, key, playerId, name);
    const had = ctx.db.first("SELECT 1 AS one FROM recovery_codes WHERE account_id = ?", playerId);
    return json({ recoveryCodes: had ? [] : newRecoveryCodes(ctx, playerId) });
  });
}

const signOutOtherBrowsers = (ctx: Ctx, playerId: string) =>
  ctx.db.run(
    "DELETE FROM web_sessions WHERE player_id = ? AND token_hash <> ?",
    playerId,
    sha256Hex(cookie(ctx.request, "session")),
  );

/** Also signs out every other browser, since the passkey may be on a lost device. */
function removePasskey(ctx: Ctx): Response {
  requireRecentSignIn(ctx.db, cookie(ctx.request, "session"));
  const player = me(ctx);
  ctx.tx(() => {
    const count = ctx.db.first<{ n: number }>("SELECT COUNT(*) AS n FROM passkeys WHERE account_id = ?", player.id)!.n;
    const removed = ctx.db.change("DELETE FROM passkeys WHERE credential_id = ? AND account_id = ?", ctx.params.id, player.id);
    if (removed === 0) throw new HttpError(404, "that passkey is gone");
    if (count === 1 && player.discord_id === null) {
      throw new HttpError(400, "this is your only way to sign in: add another passkey or Discord first");
    }
    signOutOtherBrowsers(ctx, player.id);
  });
  return empty();
}

/**
 * Leaves passkeys as the way in, so it takes one that works at the current
 * address. An approval given to the Discord ID moves to the account. The name
 * stays; the picture, which was Discord's, goes.
 */
function unlinkDiscord(ctx: Ctx): Response {
  requireRecentSignIn(ctx.db, cookie(ctx.request, "session"));
  ctx.tx(() => {
    const player = me(ctx);
    if (player.discord_id === null) throw new HttpError(400, "this account does not sign in with Discord");
    if (!ctx.db.first("SELECT 1 AS one FROM passkeys WHERE account_id = ? AND rp_id = ?", player.id, rpId(ctx.env))) {
      throw new HttpError(400, "add a passkey first, or you would have no way to sign in");
    }
    if (isAdmin(ctx.env, player) && !adminAccountIds(ctx.env).has(player.id)) {
      throw new HttpError(400, `you are an administrator by your Discord ID: add ${player.id} to ADMIN_PLAYER_IDS first`);
    }
    ctx.db.run(
      `UPDATE players SET discord_id = NULL, avatar_url = NULL,
         allowed_at = COALESCE(allowed_at, (SELECT added_at FROM allowed_players WHERE discord_id = ?))
       WHERE id = ?`,
      player.discord_id,
      player.id,
    );
    // Left behind, it would let that Discord account make a second vault.
    ctx.db.run("DELETE FROM allowed_players WHERE discord_id = ?", player.discord_id);
    signOutOtherBrowsers(ctx, player.id);
    console.log(`Discord unlinked: account ${player.id}`);
  });
  return empty();
}

function replaceCodes(ctx: Ctx): Response {
  requireRecentSignIn(ctx.db, cookie(ctx.request, "session"));
  return ctx.tx(() => json({ recoveryCodes: newRecoveryCodes(ctx, ctx.caller!.playerId) }));
}

const open = (surface: Surface): Route[] => [
  { method: "POST", surface, path: "/auth/passkey/login/start", access: "public", handler: startSignIn },
  { method: "POST", surface, path: "/auth/passkey/login/finish", access: "public", handler: finishSignIn },
  { method: "POST", surface, path: "/auth/recovery", access: "public", handler: recover },
];

const mine = { surface: "player", access: "signedIn" } as const;

export const routes: Route[] = [
  ...open("player"),
  ...open("admin"),
  // Accounts are made on the player site only.
  { method: "POST", surface: "player", path: "/auth/passkey/register/start", access: "public", handler: startSignUp },
  { method: "POST", surface: "player", path: "/auth/passkey/register/finish", access: "public", handler: finishSignUp },
  { ...mine, method: "GET", path: "/api/players/me/sign-in", handler: methods },
  { ...mine, method: "POST", path: "/api/players/me/passkeys/start", handler: startAdd },
  { ...mine, method: "POST", path: "/api/players/me/passkeys", handler: finishAdd },
  { ...mine, method: "DELETE", path: "/api/players/me/passkeys/:id", handler: removePasskey },
  { ...mine, method: "POST", path: "/api/players/me/recovery-codes", handler: replaceCodes },
  { ...mine, method: "DELETE", path: "/api/players/me/discord", handler: unlinkDiscord },
];
