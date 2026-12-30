-- +goose Up
-- How fast one player can sell, so that a large store of goods cannot be turned
-- into coins all at once. Editable on the admin page. The coin limit is never
-- below the highest price the shop pays, or that item could not be sold.
ALTER TABLE economy_config ADD COLUMN sell_items_per_minute INTEGER NOT NULL DEFAULT 2000;
ALTER TABLE economy_config ADD COLUMN sell_items_per_hour INTEGER NOT NULL DEFAULT 10000;
ALTER TABLE economy_config ADD COLUMN sell_coins_per_hour INTEGER NOT NULL DEFAULT 500000;
UPDATE economy_config SET sell_coins_per_hour =
    MAX(sell_coins_per_hour, COALESCE((SELECT MAX(sell_price) FROM shop_listings), 0));

CREATE INDEX wallet_transactions_player_time_idx ON wallet_transactions(player_id, created_at);

-- +goose Down
DROP INDEX wallet_transactions_player_time_idx;
ALTER TABLE economy_config DROP COLUMN sell_coins_per_hour;
ALTER TABLE economy_config DROP COLUMN sell_items_per_hour;
ALTER TABLE economy_config DROP COLUMN sell_items_per_minute;
