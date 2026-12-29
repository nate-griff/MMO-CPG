-- +goose Up
-- Dashboard sign-ins. Only a hash of each cookie is kept.
CREATE TABLE web_sessions (
    token_hash TEXT PRIMARY KEY,
    player_id TEXT NOT NULL REFERENCES players(id),
    expires_at TIMESTAMP NOT NULL
);

CREATE TABLE meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

-- Who may sign in, besides the administrators named in ADMIN_DISCORD_IDS.
CREATE TABLE allowed_players (
    discord_id TEXT PRIMARY KEY CHECK (discord_id <> ''),
    added_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    added_by TEXT NOT NULL DEFAULT ''
);

-- People who signed in with Discord and wait for an administrator.
CREATE TABLE access_requests (
    discord_id TEXT PRIMARY KEY,
    username TEXT NOT NULL,
    avatar_url TEXT,
    requested_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_attempt_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- The in-game identity a player's own mod reports when it links. Unverified,
-- for display only.
ALTER TABLE device_links ADD COLUMN subject_id TEXT;
ALTER TABLE device_links ADD COLUMN subject_name TEXT;
ALTER TABLE adapter_tokens ADD COLUMN subject_id TEXT;
ALTER TABLE adapter_tokens ADD COLUMN subject_name TEXT;
