-- +goose Up
-- The shop paid far more for some goods than it cost to get them through
-- villager trades: sand cut to glass panes buys an emerald for about 25 coins,
-- and villagers sell goods for emeralds. Sell prices come down so that such a
-- way pays at most a quarter more than the goods cost
-- (docs/economy/crop-pricing.md). Emeralds sell for 25, and emerald and lapis
-- blocks for nine times their item. Buy prices do not change.
--
-- A listing is repriced only if it is still exactly as shipped.
CREATE TEMP TABLE loop_reprice (
    subcategory TEXT, old_sell INTEGER, buy INTEGER, old_tier INTEGER, new_sell INTEGER, new_tier INTEGER
);
INSERT INTO loop_reprice VALUES
    ('Emerald', 220, 660, 10, 25, 6),
    ('EmeraldBlock', 1821, 7288, 10, 225, 10),
    ('LapisLazuli', 53, 106, 7, 30, 6),
    ('LapisBlock', 438, 1317, 10, 270, 10),
    ('Glowstone', 147, 444, 9, 123, 9),
    ('GlowstoneDust', 35, 72, 7, 30, 6),
    ('EnderPearl', 220, 660, 10, 154, 10),
    ('EnderEye', 245, 738, 10, 224, 10),
    ('ExperienceBottle', 100, 200, 9, 92, 9),
    ('QuartzBlock', 298, 897, 10, 30, 6),
    ('GoldenCarrot', 195, 588, 10, 30, 6),
    ('PumpkinPie', 121, 366, 9, 7, 3),
    ('Apple', 13, 28, 5, 7, 3),
    ('Bread', 38, 78, 7, 5, 3),
    ('CookedPorkchop', 22, 44, 6, 6, 3),
    ('CookedChicken', 13, 28, 5, 3, 2),
    ('Arrow', 2, 6, 1, 1, 1),
    ('Charcoal', 45, 92, 7, 30, 6);

CREATE TEMP TABLE loop_shipped AS
    SELECT r.* FROM loop_reprice r JOIN shop_listings s ON s.game_id = 'minecraft' AND s.subcategory = r.subcategory
    WHERE s.sell_price = r.old_sell AND s.buy_price = r.buy;

UPDATE shop_listings SET sell_price = (SELECT r.new_sell FROM loop_shipped r WHERE r.subcategory = shop_listings.subcategory)
    WHERE game_id = 'minecraft' AND subcategory IN (SELECT subcategory FROM loop_shipped);

-- base_tier follows the usual clamp(floor(2*ln(sell_price)), 1, 10).
UPDATE game_item_mappings SET base_tier = (SELECT r.new_tier FROM loop_shipped r WHERE r.subcategory = game_item_mappings.subcategory)
    WHERE game_id = 'minecraft'
      AND EXISTS (SELECT 1 FROM loop_shipped r WHERE r.subcategory = game_item_mappings.subcategory AND r.old_tier = game_item_mappings.base_tier);

DROP TABLE loop_shipped;
DROP TABLE loop_reprice;

-- +goose Down
CREATE TEMP TABLE loop_reprice (
    subcategory TEXT, old_sell INTEGER, buy INTEGER, old_tier INTEGER, new_sell INTEGER, new_tier INTEGER
);
INSERT INTO loop_reprice VALUES
    ('Emerald', 220, 660, 10, 25, 6),
    ('EmeraldBlock', 1821, 7288, 10, 225, 10),
    ('LapisLazuli', 53, 106, 7, 30, 6),
    ('LapisBlock', 438, 1317, 10, 270, 10),
    ('Glowstone', 147, 444, 9, 123, 9),
    ('GlowstoneDust', 35, 72, 7, 30, 6),
    ('EnderPearl', 220, 660, 10, 154, 10),
    ('EnderEye', 245, 738, 10, 224, 10),
    ('ExperienceBottle', 100, 200, 9, 92, 9),
    ('QuartzBlock', 298, 897, 10, 30, 6),
    ('GoldenCarrot', 195, 588, 10, 30, 6),
    ('PumpkinPie', 121, 366, 9, 7, 3),
    ('Apple', 13, 28, 5, 7, 3),
    ('Bread', 38, 78, 7, 5, 3),
    ('CookedPorkchop', 22, 44, 6, 6, 3),
    ('CookedChicken', 13, 28, 5, 3, 2),
    ('Arrow', 2, 6, 1, 1, 1),
    ('Charcoal', 45, 92, 7, 30, 6);

CREATE TEMP TABLE loop_shipped AS
    SELECT r.* FROM loop_reprice r JOIN shop_listings s ON s.game_id = 'minecraft' AND s.subcategory = r.subcategory
    WHERE s.sell_price = r.new_sell AND s.buy_price = r.buy;

UPDATE shop_listings SET sell_price = (SELECT r.old_sell FROM loop_shipped r WHERE r.subcategory = shop_listings.subcategory)
    WHERE game_id = 'minecraft' AND subcategory IN (SELECT subcategory FROM loop_shipped);

-- base_tier follows the usual clamp(floor(2*ln(sell_price)), 1, 10).
UPDATE game_item_mappings SET base_tier = (SELECT r.old_tier FROM loop_shipped r WHERE r.subcategory = game_item_mappings.subcategory)
    WHERE game_id = 'minecraft'
      AND EXISTS (SELECT 1 FROM loop_shipped r WHERE r.subcategory = game_item_mappings.subcategory AND r.new_tier = game_item_mappings.base_tier);

DROP TABLE loop_shipped;
DROP TABLE loop_reprice;
