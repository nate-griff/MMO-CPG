-- +goose Up
-- Sign-in with Discord, passkeys or both. An account may now have no Discord ID,
-- and SQLite cannot drop NOT NULL, so players is rebuilt. Other tables point at
-- it, so their checks wait until the rows are back under the same name.
PRAGMA defer_foreign_keys = ON;

CREATE TABLE players_copy AS SELECT * FROM players;
DROP TABLE players;
CREATE TABLE players (
    id TEXT PRIMARY KEY,
    discord_id TEXT UNIQUE CHECK (discord_id <> ''),
    username TEXT NOT NULL,
    avatar_url TEXT,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- When an administrator let this account in. An account is also let in by
    -- its Discord ID in allowed_players, or by being an administrator.
    allowed_at TIMESTAMP
);
INSERT INTO players (id, discord_id, username, avatar_url, created_at, allowed_at)
    SELECT id, discord_id, username, avatar_url, created_at,
        (SELECT added_at FROM allowed_players a WHERE a.discord_id = players_copy.discord_id)
    FROM players_copy;
DROP TABLE players_copy;

-- A passkey belongs to an account: a player, or a request that no administrator
-- has approved yet, which has no player row. So there is no foreign key.
CREATE TABLE passkeys (
    credential_id TEXT PRIMARY KEY,
    account_id TEXT NOT NULL,
    -- The web address the passkey was made for. It works for no other.
    rp_id TEXT NOT NULL,
    public_key TEXT NOT NULL,
    algorithm INTEGER NOT NULL,
    sign_count INTEGER NOT NULL DEFAULT 0,
    name TEXT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_used_at TIMESTAMP
);
CREATE INDEX passkeys_account_idx ON passkeys(account_id);

-- One use each. Only a hash is kept.
CREATE TABLE recovery_codes (
    code_hash TEXT PRIMARY KEY,
    account_id TEXT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    used_at TIMESTAMP
);
CREATE INDEX recovery_codes_account_idx ON recovery_codes(account_id);

-- Accounts without a Discord sign-in that wait for an administrator.
-- access_requests holds the Discord ones.
CREATE TABLE account_requests (
    account_id TEXT PRIMARY KEY,
    username TEXT NOT NULL,
    requested_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_attempt_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- A passkey challenge, or the state of adding Discord to an account, until it
-- is used once or runs out.
CREATE TABLE auth_challenges (
    challenge_hash TEXT PRIMARY KEY,
    purpose TEXT NOT NULL,
    account_id TEXT,
    username TEXT,
    expires_at TIMESTAMP NOT NULL
);

-- When the person last proved who they are in this session. Changing how an
-- account signs in takes a recent one. Sessions from before have none.
ALTER TABLE web_sessions ADD COLUMN signed_in_at TIMESTAMP;

-- The log names the administrator's account, since not every one has Discord.
CREATE TABLE admin_log_new (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    admin_player_id TEXT,
    admin_discord_id TEXT,
    action TEXT NOT NULL CHECK (action <> ''),
    detail TEXT NOT NULL DEFAULT ''
);
INSERT INTO admin_log_new (id, at, admin_player_id, admin_discord_id, action, detail)
    SELECT l.id, l.at, p.id, l.admin_discord_id, l.action, l.detail
    FROM admin_log l LEFT JOIN players p ON p.discord_id = l.admin_discord_id;
DROP TABLE admin_log;
ALTER TABLE admin_log_new RENAME TO admin_log;

-- +goose Down
ALTER TABLE web_sessions DROP COLUMN signed_in_at;
DROP TABLE auth_challenges;
DROP TABLE account_requests;
DROP TABLE recovery_codes;
DROP TABLE passkeys;
