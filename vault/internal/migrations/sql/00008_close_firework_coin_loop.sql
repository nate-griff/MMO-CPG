-- +goose Up
-- One paper and one gunpowder craft three firework rockets. At the shipped
-- prices that was 94 coins in and 132 coins out, without limit. The rocket's
-- sell price drops to 31 (93 for three), and its tier follows the usual
-- clamp(floor(2*ln(sell_price)), 1, 10) rule. Rows an administrator has
-- already changed are left alone.
UPDATE shop_listings SET sell_price = 31
 WHERE game_id = 'minecraft' AND subcategory = 'FireworkRocket' AND sell_price = 44 AND buy_price = 90;
UPDATE game_item_mappings SET base_tier = 6
 WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:firework_rocket' AND base_tier = 7;

-- +goose Down
UPDATE shop_listings SET sell_price = 44
 WHERE game_id = 'minecraft' AND subcategory = 'FireworkRocket' AND sell_price = 31 AND buy_price = 90;
UPDATE game_item_mappings SET base_tier = 7
 WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:firework_rocket' AND base_tier = 6;
