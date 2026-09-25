-- +goose Up
CREATE TABLE players (
    id TEXT PRIMARY KEY,
    discord_id TEXT NOT NULL UNIQUE,
    username TEXT NOT NULL,
    avatar_url TEXT,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE canonical_items (
    id TEXT PRIMARY KEY,
    owner_id TEXT NOT NULL REFERENCES players(id),
    category TEXT NOT NULL,
    subcategory TEXT NOT NULL,
    tier INTEGER NOT NULL,
    material TEXT,
    element TEXT,
    stats_json TEXT NOT NULL DEFAULT '{}',
    quantity INTEGER NOT NULL DEFAULT 1,
    origin_game TEXT NOT NULL,
    origin_item_id TEXT NOT NULL,
    tags_json TEXT NOT NULL DEFAULT '[]',
    vault_state TEXT NOT NULL DEFAULT 'Stored',
    checked_out_to_game_id TEXT,
    checked_out_to_session_id TEXT,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE import_rules (
    id TEXT PRIMARY KEY,
    game_id TEXT NOT NULL,
    category TEXT NOT NULL,
    allowed INTEGER NOT NULL DEFAULT 1,
    subcategory_allowlist_json TEXT,
    subcategory_denylist_json TEXT,
    max_tier INTEGER,
    translation_json TEXT NOT NULL DEFAULT '{}',
    UNIQUE(game_id, category)
);

CREATE TABLE checkout_sessions (
    id TEXT PRIMARY KEY,
    player_id TEXT NOT NULL REFERENCES players(id),
    game_id TEXT NOT NULL,
    item_ids_json TEXT NOT NULL DEFAULT '[]',
    started_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_heartbeat_at TIMESTAMP,
    ended_at TIMESTAMP,
    status TEXT NOT NULL DEFAULT 'Active'
);

CREATE TABLE sessions (
    token TEXT PRIMARY KEY,
    data BLOB NOT NULL,
    expiry REAL NOT NULL
);
CREATE INDEX sessions_expiry_idx ON sessions(expiry);

-- +goose Down
DROP TABLE sessions;
DROP TABLE checkout_sessions;
DROP TABLE import_rules;
DROP TABLE canonical_items;
DROP TABLE players;
