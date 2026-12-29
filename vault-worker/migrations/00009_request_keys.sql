-- +goose Up
-- request_keys remembers each keyed request that changed something, so that a
-- client which never saw the answer can send it again without acting twice
-- (issue #104). The row is written in the same transaction as the change, so
-- neither exists without the other. Rows are never pruned: a client may hold a
-- request back for any length of time, and a forgotten key would act again.
CREATE TABLE request_keys (
    request_key TEXT PRIMARY KEY,
    player_id TEXT NOT NULL REFERENCES players(id),
    request_hash TEXT NOT NULL,
    response_json TEXT NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- +goose Down
DROP TABLE request_keys;
