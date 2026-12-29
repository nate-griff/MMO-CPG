-- +goose Up
-- Mods an administrator has allowed although the vault's list refuses them.
-- No row means blocked, so a mod added to the list later starts blocked.
CREATE TABLE unblocked_mods (
    game_id TEXT NOT NULL,
    mod_id TEXT NOT NULL,
    unblocked_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (game_id, mod_id)
);

-- +goose Down
DROP TABLE unblocked_mods;
