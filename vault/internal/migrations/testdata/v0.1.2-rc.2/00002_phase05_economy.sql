-- +goose Up
CREATE TABLE wallets (
    player_id TEXT PRIMARY KEY REFERENCES players(id),
    balance INTEGER NOT NULL DEFAULT 0 CHECK (balance >= 0),
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE wallet_transactions (
    id TEXT PRIMARY KEY,
    player_id TEXT NOT NULL REFERENCES players(id),
    amount INTEGER NOT NULL,
    balance_after INTEGER NOT NULL,
    reason TEXT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX wallet_transactions_player_idx ON wallet_transactions(player_id);

CREATE TABLE vault_capacities (
    player_id TEXT PRIMARY KEY REFERENCES players(id),
    slots INTEGER NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE economy_config (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    starting_slots INTEGER NOT NULL DEFAULT 25,
    slots_per_band INTEGER NOT NULL DEFAULT 5,
    band_base_cost INTEGER NOT NULL DEFAULT 50,
    band_growth_percent INTEGER NOT NULL DEFAULT 15,
    max_slots INTEGER NOT NULL DEFAULT 1000,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
INSERT INTO economy_config (id) VALUES (1);

INSERT INTO wallets (player_id) SELECT id FROM players;
INSERT INTO vault_capacities (player_id, slots)
    SELECT id, (SELECT starting_slots FROM economy_config WHERE id = 1) FROM players;

-- +goose Down
DROP TABLE economy_config;
DROP TABLE vault_capacities;
DROP TABLE wallet_transactions;
DROP TABLE wallets;
