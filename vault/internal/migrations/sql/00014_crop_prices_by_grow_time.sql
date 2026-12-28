-- +goose Up
-- Crop prices now account for how long a crop takes to grow in real playing
-- time. The method and its inputs are in docs/economy/crop-pricing.md.
--
-- Stardew sell prices go up, because its crops take far longer. Minecraft sell
-- prices do not change. Minecraft buy prices for the shared crops go up only so
-- that no crop can be bought in one game for less than it sells for in another.
-- Pumpkin does not change.
--
-- A crop type is repriced only if every listing of it, in every game, is still
-- exactly as shipped. If an administrator changed, added or removed any one of
-- them, the whole type is left alone.
CREATE TEMP TABLE crop_reprice (
    game_id TEXT, subcategory TEXT,
    old_sell INTEGER, old_buy INTEGER, old_tier INTEGER,
    new_sell INTEGER, new_buy INTEGER, new_tier INTEGER
);
INSERT INTO crop_reprice VALUES
    ('stardew',   'Parsnip',      2,  6, 1,  18,  36, 5),
    ('stardew',   'Cauliflower',  6, 16, 3,  53, 106, 7),
    ('stardew',   'Potato',       2,  6, 1,  16,  32, 5),
    ('minecraft', 'Potato',       2,  6, 1,   2,  32, 1),
    ('stardew',   'Beetroot',     2,  6, 1,  11,  22, 4),
    ('minecraft', 'Beetroot',     2,  6, 1,   2,  22, 1),
    ('stardew',   'Carrot',       3,  8, 2,  15,  30, 5),
    ('minecraft', 'Carrot',       3,  8, 2,   3,  30, 2),
    ('stardew',   'Wheat',       13, 28, 5,  31,  62, 6),
    ('minecraft', 'Wheat',       13, 28, 5,  13,  62, 5);

CREATE TEMP TABLE crop_repriceable AS
    SELECT t.subcategory FROM (SELECT subcategory, COUNT(*) AS shipped FROM crop_reprice GROUP BY subcategory) t
    WHERE t.shipped = (SELECT COUNT(*) FROM shop_listings s WHERE s.subcategory = t.subcategory)
      AND t.shipped = (SELECT COUNT(*) FROM shop_listings s JOIN crop_reprice r
                       ON r.game_id = s.game_id AND r.subcategory = s.subcategory
                       AND r.old_sell = s.sell_price AND r.old_buy = s.buy_price
                       WHERE s.subcategory = t.subcategory);

UPDATE shop_listings SET
    sell_price = (SELECT r.new_sell FROM crop_reprice r WHERE r.game_id = shop_listings.game_id AND r.subcategory = shop_listings.subcategory),
    buy_price  = (SELECT r.new_buy FROM crop_reprice r WHERE r.game_id = shop_listings.game_id AND r.subcategory = shop_listings.subcategory)
    WHERE EXISTS (SELECT 1 FROM crop_reprice r WHERE r.game_id = shop_listings.game_id AND r.subcategory = shop_listings.subcategory)
      AND subcategory IN (SELECT subcategory FROM crop_repriceable);

-- base_tier follows the usual clamp(floor(2*ln(sell_price)), 1, 10).
UPDATE game_item_mappings SET
    base_tier = (SELECT r.new_tier FROM crop_reprice r WHERE r.game_id = game_item_mappings.game_id AND r.subcategory = game_item_mappings.subcategory)
    WHERE EXISTS (SELECT 1 FROM crop_reprice r WHERE r.game_id = game_item_mappings.game_id AND r.subcategory = game_item_mappings.subcategory
                  AND r.old_tier = game_item_mappings.base_tier)
      AND subcategory IN (SELECT subcategory FROM crop_repriceable);

DROP TABLE crop_repriceable;
DROP TABLE crop_reprice;

-- +goose Down
CREATE TEMP TABLE crop_reprice (
    game_id TEXT, subcategory TEXT,
    old_sell INTEGER, old_buy INTEGER, old_tier INTEGER,
    new_sell INTEGER, new_buy INTEGER, new_tier INTEGER
);
INSERT INTO crop_reprice VALUES
    ('stardew',   'Parsnip',      2,  6, 1,  18,  36, 5),
    ('stardew',   'Cauliflower',  6, 16, 3,  53, 106, 7),
    ('stardew',   'Potato',       2,  6, 1,  16,  32, 5),
    ('minecraft', 'Potato',       2,  6, 1,   2,  32, 1),
    ('stardew',   'Beetroot',     2,  6, 1,  11,  22, 4),
    ('minecraft', 'Beetroot',     2,  6, 1,   2,  22, 1),
    ('stardew',   'Carrot',       3,  8, 2,  15,  30, 5),
    ('minecraft', 'Carrot',       3,  8, 2,   3,  30, 2),
    ('stardew',   'Wheat',       13, 28, 5,  31,  62, 6),
    ('minecraft', 'Wheat',       13, 28, 5,  13,  62, 5);

CREATE TEMP TABLE crop_repriceable AS
    SELECT t.subcategory FROM (SELECT subcategory, COUNT(*) AS shipped FROM crop_reprice GROUP BY subcategory) t
    WHERE t.shipped = (SELECT COUNT(*) FROM shop_listings s WHERE s.subcategory = t.subcategory)
      AND t.shipped = (SELECT COUNT(*) FROM shop_listings s JOIN crop_reprice r
                       ON r.game_id = s.game_id AND r.subcategory = s.subcategory
                       AND r.new_sell = s.sell_price AND r.new_buy = s.buy_price
                       WHERE s.subcategory = t.subcategory);

UPDATE shop_listings SET
    sell_price = (SELECT r.old_sell FROM crop_reprice r WHERE r.game_id = shop_listings.game_id AND r.subcategory = shop_listings.subcategory),
    buy_price  = (SELECT r.old_buy FROM crop_reprice r WHERE r.game_id = shop_listings.game_id AND r.subcategory = shop_listings.subcategory)
    WHERE EXISTS (SELECT 1 FROM crop_reprice r WHERE r.game_id = shop_listings.game_id AND r.subcategory = shop_listings.subcategory)
      AND subcategory IN (SELECT subcategory FROM crop_repriceable);

UPDATE game_item_mappings SET
    base_tier = (SELECT r.old_tier FROM crop_reprice r WHERE r.game_id = game_item_mappings.game_id AND r.subcategory = game_item_mappings.subcategory)
    WHERE EXISTS (SELECT 1 FROM crop_reprice r WHERE r.game_id = game_item_mappings.game_id AND r.subcategory = game_item_mappings.subcategory
                  AND r.new_tier = game_item_mappings.base_tier)
      AND subcategory IN (SELECT subcategory FROM crop_repriceable);

DROP TABLE crop_repriceable;
DROP TABLE crop_reprice;
