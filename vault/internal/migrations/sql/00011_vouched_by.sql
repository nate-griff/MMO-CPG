-- +goose Up
-- vouched_by says who last brought an item or some coins into the vault:
-- 'client', 'server:<id>', or 'vault' for what the vault made itself. It is a
-- record only; nothing acts on it.
ALTER TABLE canonical_items ADD COLUMN vouched_by TEXT NOT NULL DEFAULT 'client' CHECK (vouched_by <> '');
ALTER TABLE wallet_transactions ADD COLUMN vouched_by TEXT NOT NULL DEFAULT 'client' CHECK (vouched_by <> '');

-- Every existing item stays 'client', shop purchases too: imports have been
-- stacked onto shop-bought rows, so those cannot be told apart.
UPDATE wallet_transactions SET vouched_by = 'vault' WHERE reason IN ('shop_buy', 'slot_purchase');

-- +goose Down
ALTER TABLE wallet_transactions DROP COLUMN vouched_by;
ALTER TABLE canonical_items DROP COLUMN vouched_by;
