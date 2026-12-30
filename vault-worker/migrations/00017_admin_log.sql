-- +goose Up
-- What administrators changed. Rows are only ever added. The Discord ID is
-- kept rather than a player id, so that a row still names someone by itself.
CREATE TABLE admin_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    admin_discord_id TEXT NOT NULL,
    action TEXT NOT NULL CHECK (action <> ''),
    detail TEXT NOT NULL DEFAULT ''
);

-- +goose Down
DROP TABLE admin_log;
