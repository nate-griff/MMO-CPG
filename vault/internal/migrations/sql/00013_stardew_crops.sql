-- +goose Up
-- Stardew Valley's first version: seven base crops, sold and bought for coins
-- (docs/superpowers/specs/2026-12-28-stardew-adapter-design.md).
--
-- Numbered 13 because 10 to 12 belong to the Phase 1.5 game server work.
--
-- Prices are this project's own, not the game's. Crops that Minecraft also
-- has copy its prices, so that no type can be bought in one game for less than
-- it sells for in another. base_tier follows the usual
-- clamp(floor(2*ln(sell_price)), 1, 10).
--
-- Material is left NULL: a shop purchase has none, and the claim looks the
-- native id up by (category, subcategory).
INSERT INTO import_rules (id, game_id, category, allowed, max_tier) VALUES
    (lower(hex(randomblob(16))), 'stardew', 'Material', 1, 10);

INSERT INTO game_item_mappings (id, game_id, native_item_id, category, subcategory, base_tier) VALUES
    (lower(hex(randomblob(16))), 'stardew', '(O)24', 'Material', 'Parsnip', 1),
    (lower(hex(randomblob(16))), 'stardew', '(O)190', 'Material', 'Cauliflower', 3),
    (lower(hex(randomblob(16))), 'stardew', '(O)192', 'Material', 'Potato', 1),
    (lower(hex(randomblob(16))), 'stardew', '(O)284', 'Material', 'Beetroot', 1),
    (lower(hex(randomblob(16))), 'stardew', '(O)Carrot', 'Material', 'Carrot', 2),
    (lower(hex(randomblob(16))), 'stardew', '(O)262', 'Material', 'Wheat', 5),
    (lower(hex(randomblob(16))), 'stardew', '(O)276', 'Material', 'Pumpkin', 9);

INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price) VALUES
    (lower(hex(randomblob(16))), 'stardew', 'Material', 'Parsnip', 2, 6),
    (lower(hex(randomblob(16))), 'stardew', 'Material', 'Cauliflower', 6, 16),
    (lower(hex(randomblob(16))), 'stardew', 'Material', 'Potato', 2, 6),
    (lower(hex(randomblob(16))), 'stardew', 'Material', 'Beetroot', 2, 6),
    (lower(hex(randomblob(16))), 'stardew', 'Material', 'Carrot', 3, 8),
    (lower(hex(randomblob(16))), 'stardew', 'Material', 'Wheat', 13, 28),
    (lower(hex(randomblob(16))), 'stardew', 'Material', 'Pumpkin', 120, 360);

-- +goose Down
DELETE FROM shop_listings WHERE game_id = 'stardew';
DELETE FROM game_item_mappings WHERE game_id = 'stardew';
DELETE FROM import_rules WHERE game_id = 'stardew';
