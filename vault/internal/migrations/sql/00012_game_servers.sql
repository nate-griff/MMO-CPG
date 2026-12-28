-- +goose Up
-- A game server has its own secret, of which only the hash is kept, and acts
-- for the players who approved it.
CREATE TABLE game_servers (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL CHECK (name <> ''),
    game_id TEXT NOT NULL CHECK (game_id <> ''),
    secret_hash TEXT NOT NULL UNIQUE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_used_at TIMESTAMP,
    revoked_at TIMESTAMP
);

-- Codes a server shows a player live apart from device_links, so that none of
-- them can be redeemed for a player's own token. subject_id is the player's id
-- in the game, such as a Minecraft UUID.
CREATE TABLE server_link_codes (
    code TEXT PRIMARY KEY,
    server_id TEXT NOT NULL REFERENCES game_servers(id),
    subject_id TEXT NOT NULL CHECK (subject_id <> ''),
    subject_name TEXT NOT NULL,
    player_id TEXT REFERENCES players(id),
    status TEXT NOT NULL DEFAULT 'Pending',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMP NOT NULL
);

-- One vault player and one game account per server. Approving again replaces
-- the earlier approval.
CREATE TABLE server_grants (
    server_id TEXT NOT NULL REFERENCES game_servers(id),
    player_id TEXT NOT NULL REFERENCES players(id),
    subject_id TEXT NOT NULL CHECK (subject_id <> ''),
    subject_name TEXT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_used_at TIMESTAMP,
    revoked_at TIMESTAMP
);
CREATE UNIQUE INDEX server_grants_subject_idx ON server_grants(server_id, subject_id) WHERE revoked_at IS NULL;
CREATE UNIQUE INDEX server_grants_player_idx ON server_grants(server_id, player_id) WHERE revoked_at IS NULL;

-- +goose Down
DROP TABLE server_grants;
DROP TABLE server_link_codes;
DROP TABLE game_servers;
