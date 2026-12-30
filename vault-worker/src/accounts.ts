// Accounts: who may use the vault, access requests, new players and dashboard sessions.
import { isAllowed, isSuspended, requireRecentSignIn, sessionPlayer } from "./auth";
import type { Db } from "./db";
import type { Profile, SignIn } from "./discord";
import { adminAccountIds, isAdmin, type Env } from "./env";
import { newToken, sha256Hex } from "./hash";
import { HttpError } from "./http";
import type { PlayerRow } from "./model";
import { sqlTime } from "./time";

const sessionMs = 24 * 60 * 60_000;
export const maxAccessRequests = 100;

/** Whether an administrator approved this Discord ID, before or after it first signed in. */
export function invited(db: Db, discordId: string): boolean {
  return db.first("SELECT 1 AS one FROM allowed_players WHERE discord_id = ?", discordId) !== undefined;
}

export function createPlayer(
  db: Db,
  account: { id?: string; discordId: string | null; username: string; avatarUrl?: string | null },
): PlayerRow {
  const id = account.id ?? crypto.randomUUID();
  db.run(
    "INSERT INTO players (id, discord_id, username, avatar_url) VALUES (?, ?, ?, ?)",
    id,
    account.discordId,
    account.username,
    account.avatarUrl || null,
  );
  db.run("INSERT INTO wallets (player_id) VALUES (?)", id);
  const config = db.first<{ starting_slots: number }>("SELECT starting_slots FROM economy_config WHERE id = 1")!;
  db.run("INSERT INTO vault_capacities (player_id, slots) VALUES (?, ?)", id, config.starting_slots);
  return db.first<PlayerRow>("SELECT * FROM players WHERE id = ?", id)!;
}

/** A new dashboard session, ending the one the browser had. */
function createSession(db: Db, playerId: string, previousToken: string): string {
  db.run("DELETE FROM web_sessions WHERE expires_at <= ? OR token_hash = ?", sqlTime(), sha256Hex(previousToken));
  const { raw, hash } = newToken();
  db.run(
    "INSERT INTO web_sessions (token_hash, player_id, expires_at, signed_in_at) VALUES (?, ?, ?, ?)",
    hash,
    playerId,
    sqlTime(Date.now() + sessionMs),
    sqlTime(),
  );
  return raw;
}

/** Forgets requests nobody acted on, and the passkeys of accounts that were never approved. */
export function clearOldRequests(db: Db, env: Env): void {
  db.run("DELETE FROM access_requests WHERE last_attempt_at < datetime('now', '-30 days')");
  // An administrator named by account ID may take longer than that to first sign in.
  db.run(
    `DELETE FROM account_requests WHERE last_attempt_at < datetime('now', '-30 days')
     AND account_id NOT IN (SELECT value FROM json_each(?))`,
    JSON.stringify([...adminAccountIds(env)]),
  );
  forgetUnapproved(db);
}

/** Drops the sign-ins of accounts that are neither a player nor waiting to become one. */
export function forgetUnapproved(db: Db): void {
  const gone = "account_id NOT IN (SELECT id FROM players) AND account_id NOT IN (SELECT account_id FROM account_requests)";
  db.run(`DELETE FROM passkeys WHERE ${gone}`);
  db.run(`DELETE FROM recovery_codes WHERE ${gone}`);
}

/** Puts an account in the waiting list, or notes that it tried again. A full list takes no new ones. */
export function requestAccess(db: Db, accountId: string, username: string): boolean {
  const known = db.first("SELECT 1 AS one FROM account_requests WHERE account_id = ?", accountId);
  const waiting = db.first<{ n: number }>("SELECT COUNT(*) AS n FROM account_requests")!.n;
  if (!known && waiting >= maxAccessRequests) return false;
  db.run(
    `INSERT INTO account_requests (account_id, username) VALUES (?, ?)
     ON CONFLICT (account_id) DO UPDATE SET last_attempt_at = CURRENT_TIMESTAMP`,
    accountId,
    username,
  );
  return true;
}

export type Admission = { token: string } | { pending: true; accountId: string };

/** Signs in an account that has proved who it is by a passkey or a recovery code. Call inside a transaction. */
export function admit(db: Db, env: Env, accountId: string, previousToken: string): Admission {
  clearOldRequests(db, env);
  let player = db.first<PlayerRow>("SELECT * FROM players WHERE id = ?", accountId);
  if (!player) {
    const request = db.first<{ username: string }>("SELECT username FROM account_requests WHERE account_id = ?", accountId);
    const admin = isAdmin(env, { id: accountId, discord_id: null });
    if (!request && !admin) throw new HttpError(400, "this account is no longer waiting: make a new one");
    if (!admin) {
      requestAccess(db, accountId, request!.username);
      return { pending: true, accountId };
    }
    player = createPlayer(db, { id: accountId, discordId: null, username: request?.username ?? "admin" });
  } else if (!isAdmin(env, player) && isSuspended(db, player.id)) {
    // They see the same page as someone waiting, and no request is added.
    console.log(`sign-in refused, suspended: account ${player.id}`);
    return { pending: true, accountId };
  } else if (!isAllowed(db, env, player.id)) {
    requestAccess(db, player.id, player.username);
    return { pending: true, accountId };
  }
  db.run("DELETE FROM account_requests WHERE account_id = ?", accountId);
  return { token: createSession(db, player.id, previousToken) };
}

/** Call inside a transaction. */
export function signIn(db: Db, env: Env, profile: Profile, previousToken: string): SignIn {
  db.run("DELETE FROM web_sessions WHERE token_hash = ?", sha256Hex(previousToken));
  clearOldRequests(db, env);
  let player = db.first<PlayerRow>("SELECT * FROM players WHERE discord_id = ?", profile.id);
  if (player) {
    db.run(
      "UPDATE players SET username = ?, avatar_url = ? WHERE id = ?",
      profile.username,
      profile.avatarUrl || null,
      player.id,
    );
  }
  // They see the same page as someone waiting, and no request is added.
  if (player && !isAdmin(env, { id: player.id, discord_id: profile.id }) && isSuspended(db, player.id)) {
    console.log(`sign-in refused, suspended: Discord ID ${profile.id}`);
    return { pending: true };
  }
  const allowed = player ? isAllowed(db, env, player.id) : isAdmin(env, { id: "", discord_id: profile.id }) || invited(db, profile.id);
  if (!allowed) {
    const known = db.first("SELECT 1 AS one FROM access_requests WHERE discord_id = ?", profile.id);
    const waiting = db.first<{ n: number }>("SELECT COUNT(*) AS n FROM access_requests")!.n;
    if (known || waiting < maxAccessRequests) {
      db.run(
        `INSERT INTO access_requests (discord_id, username, avatar_url) VALUES (?, ?, ?)
         ON CONFLICT (discord_id) DO UPDATE SET username = excluded.username, avatar_url = excluded.avatar_url,
           last_attempt_at = CURRENT_TIMESTAMP`,
        profile.id,
        profile.username,
        profile.avatarUrl || null,
      );
    }
    console.log(`sign-in waits for approval: Discord ID ${profile.id}`);
    return { pending: true };
  }
  db.run("DELETE FROM access_requests WHERE discord_id = ?", profile.id);
  player ??= createPlayer(db, { discordId: profile.id, username: profile.username, avatarUrl: profile.avatarUrl });
  return { token: createSession(db, player.id, previousToken) };
}

export function signOut(db: Db, token: string): void {
  db.run("DELETE FROM web_sessions WHERE token_hash = ?", sha256Hex(token));
}

// Adding Discord to an account that is signed in.

const linkState = "discord-link";
/** Marks an OAuth state as one that adds Discord, so that a stale one never signs anybody in. */
export const linkStatePrefix = "link-";

export function startDiscordLink(db: Db, env: Env, sessionToken: string, state: string): void {
  const sessionPlayerId = sessionPlayer(db, sessionToken);
  const player = sessionPlayerId && db.first<PlayerRow>("SELECT * FROM players WHERE id = ?", sessionPlayerId);
  if (!player || !isAllowed(db, env, player.id)) throw new HttpError(401, "unauthorized");
  if (player.discord_id !== null) throw new HttpError(400, "this account already signs in with Discord");
  requireRecentSignIn(db, sessionToken);
  db.run("DELETE FROM auth_challenges WHERE expires_at <= ?", sqlTime());
  db.run(
    "INSERT INTO auth_challenges (challenge_hash, purpose, account_id, expires_at) VALUES (?, ?, ?, ?)",
    sha256Hex(state),
    linkState,
    player.id,
    sqlTime(Date.now() + 10 * 60_000),
  );
}

/** Call inside a transaction. Throws with what to tell the player. */
export function linkDiscord(db: Db, profile: Profile, sessionPlayerId: string | undefined, state: string): void {
  const started = db.first<{ account_id: string }>(
    "DELETE FROM auth_challenges WHERE challenge_hash = ? AND purpose = ? AND expires_at > ? RETURNING account_id",
    sha256Hex(state),
    linkState,
    sqlTime(),
  );
  if (!started || started.account_id !== sessionPlayerId) {
    throw new HttpError(400, "Sign in again, then add Discord from the Account tab.");
  }
  if (db.first("SELECT 1 AS one FROM players WHERE discord_id = ?", profile.id)) {
    throw new HttpError(409, "That Discord account already has a vault of its own. Joining two vaults is not supported yet.");
  }
  const changed = db.change(
    "UPDATE players SET discord_id = ?, username = ?, avatar_url = ? WHERE id = ? AND discord_id IS NULL",
    profile.id,
    profile.username,
    profile.avatarUrl || null,
    started.account_id,
  );
  if (changed === 0) throw new HttpError(400, "This account already signs in with Discord.");
  db.run("DELETE FROM access_requests WHERE discord_id = ?", profile.id);
}
