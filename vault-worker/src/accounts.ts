// Sign-in: the allowlist, access requests, new players and dashboard sessions.
import { isAllowed, isSuspended } from "./auth";
import type { Db } from "./db";
import type { Profile, SignIn } from "./discord";
import { adminIds, type Env } from "./env";
import { newToken, sha256Hex } from "./hash";
import type { PlayerRow } from "./model";
import { sqlTime } from "./time";

const sessionMs = 24 * 60 * 60_000;
export const maxAccessRequests = 100;

function listed(db: Db, env: Env, discordId: string): boolean {
  return adminIds(env).has(discordId) || db.first("SELECT 1 AS one FROM allowed_players WHERE discord_id = ?", discordId) !== undefined;
}

function createPlayer(db: Db, profile: Profile): PlayerRow {
  const id = crypto.randomUUID();
  db.run(
    "INSERT INTO players (id, discord_id, username, avatar_url) VALUES (?, ?, ?, ?)",
    id,
    profile.id,
    profile.username,
    profile.avatarUrl || null,
  );
  db.run("INSERT INTO wallets (player_id) VALUES (?)", id);
  const config = db.first<{ starting_slots: number }>("SELECT starting_slots FROM economy_config WHERE id = 1")!;
  db.run("INSERT INTO vault_capacities (player_id, slots) VALUES (?, ?)", id, config.starting_slots);
  return db.first<PlayerRow>("SELECT * FROM players WHERE id = ?", id)!;
}

/** Call inside a transaction. */
export function signIn(db: Db, env: Env, profile: Profile, previousToken: string): SignIn {
  db.run("DELETE FROM web_sessions WHERE expires_at <= ? OR token_hash = ?", sqlTime(), sha256Hex(previousToken));
  db.run("DELETE FROM access_requests WHERE last_attempt_at < datetime('now', '-30 days')");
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
  if (player && !adminIds(env).has(profile.id) && isSuspended(db, player.id)) {
    console.log(`sign-in refused, suspended: Discord ID ${profile.id}`);
    return { pending: true };
  }
  if (!listed(db, env, profile.id)) {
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
  player ??= createPlayer(db, profile);
  const { raw, hash } = newToken();
  db.run(
    "INSERT INTO web_sessions (token_hash, player_id, expires_at) VALUES (?, ?, ?)",
    hash,
    player.id,
    sqlTime(Date.now() + sessionMs),
  );
  return { token: raw };
}

export function signOut(db: Db, token: string): void {
  db.run("DELETE FROM web_sessions WHERE token_hash = ?", sha256Hex(token));
}

export { isAllowed };
