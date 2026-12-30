-- +goose Up
-- A suspended player keeps everything but cannot use the vault until it is
-- lifted. Removing a player from the list is separate.
CREATE TABLE suspensions (
    player_id TEXT PRIMARY KEY REFERENCES players(id),
    reason TEXT NOT NULL DEFAULT '',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- What a shop trade was for. Empty for anything else, and for older trades.
ALTER TABLE wallet_transactions ADD COLUMN game_id TEXT;
ALTER TABLE wallet_transactions ADD COLUMN subcategory TEXT;
ALTER TABLE wallet_transactions ADD COLUMN quantity INTEGER;

-- +goose Down
ALTER TABLE wallet_transactions DROP COLUMN quantity;
ALTER TABLE wallet_transactions DROP COLUMN subcategory;
ALTER TABLE wallet_transactions DROP COLUMN game_id;
DROP TABLE suspensions;
