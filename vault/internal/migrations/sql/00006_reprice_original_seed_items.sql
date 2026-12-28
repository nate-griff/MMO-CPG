-- +goose Up
-- Issue #117: reprice the 11 original Material/BuildingBlock seed items from
-- 00003_phase1_minecraft.sql to the project owner's tuned economy values in
-- docs/economy/initial-economy-table.csv.
--
-- Background. 00003 seeded 11 items (Cobblestone, OakLog, Coal, CopperIngot,
-- Redstone, LapisLazuli, IronIngot, GoldIngot, Emerald, Diamond,
-- NetheriteScrap) with hand-picked, "illustrative" prices and coarse
-- hand-picked tiers, before the tuned economy table existed. 00005 then added
-- 150 further Material items priced straight from that table, but had to drop
-- the table's rows for these same 11 items (re-inserting them would violate
-- game_item_mappings' UNIQUE(game_id, native_item_id) and shop_listings'
-- UNIQUE(game_id, subcategory), and shipped rows are never edited in place).
-- The result was a pricing discontinuity -- Diamond sold for 25 while
-- comparable new items sold for thousands. The project owner's decision on
-- #117: use the new CSV values for these 11; the old values were never
-- balanced. This migration applies that decision as an UPDATE, in its own new
-- version, because goose tracks applied migrations by version number and never
-- by content: 00003 and 00005 have already shipped in tagged releases, so
-- editing either would silently do nothing on every real upgrade path.
--
-- Guard. Every UPDATE below is restricted to rows that are still at the exact
-- values 00003 originally shipped (the old sell_price/buy_price for a
-- shop_listings row, the old base_tier for a game_item_mappings row). A live
-- deployment's admin may already have retuned one of these rows through the
-- admin panel (AdminShopHandler.Replace / AdminCatalogHandler.Replace); a
-- row that no longer matches its shipped default is one somebody chose on
-- purpose, and this migration must not silently clobber it, so it simply
-- matches zero rows there. The price guard and the tier guard are independent:
-- each table's row is judged only on its own values.
--
-- Prices. shop_listings.sell_price / buy_price are set together in a single
-- UPDATE per item, straight from the CSV's sell_price / buy_price columns
-- (already validated buy_price > sell_price > 0 for every row), so each new
-- pair satisfies 00005's CHECK (sell_price >= 0) and
-- CHECK (buy_price > sell_price AND buy_price >= 0).
--
-- Tiers. game_item_mappings.base_tier is re-derived with the same formula
-- 00005 documents for the 150 expansion items, applied to the NEW sell_price:
--     base_tier = clamp(floor(2 * ln(sell_price)), 1, 10)
-- Leaving the 11 originals on their old hand-picked tiers would make the
-- catalog incoherent on the new price scale (e.g. Diamond at old tier 6 would
-- rank below Glowstone, which the formula tiers at 9). Only FUTURE imports and
-- purchases are affected: canonical_items already stored in a vault keep the
-- tier they were minted with. Every minecraft import_rules row has
-- max_tier 10, so a tier of 10 cannot block an import.
--
--   item            native_item_id             old sell/buy  ->  new sell/buy    old tier -> new tier
--   Cobblestone     minecraft:cobblestone      1 / 3         ->  4 / 10          1 -> 2   (2*ln(4)    = 2.77)
--   OakLog          minecraft:oak_log          2 / 5         ->  36 / 74         1 -> 7   (2*ln(36)   = 7.17)
--   Coal            minecraft:coal             3 / 7         ->  35 / 72         2 -> 7   (2*ln(35)   = 7.11)
--   CopperIngot     minecraft:copper_ingot     4 / 9         ->  51 / 104        2 -> 7   (2*ln(51)   = 7.86)
--   Redstone        minecraft:redstone         4 / 9         ->  13 / 28         3 -> 5   (2*ln(13)   = 5.13)
--   LapisLazuli     minecraft:lapis_lazuli     5 / 11        ->  53 / 106        3 -> 7   (2*ln(53)   = 7.94)
--   IronIngot       minecraft:iron_ingot       6 / 13        ->  73 / 148        3 -> 8   (2*ln(73)   = 8.58)
--   GoldIngot       minecraft:gold_ingot       8 / 17        ->  235 / 708       3 -> 10  (2*ln(235)  = 10.92)
--   Emerald         minecraft:emerald          15 / 30       ->  220 / 660       5 -> 10  (2*ln(220)  = 10.79)
--   Diamond         minecraft:diamond          25 / 50       ->  2200 / 11000    6 -> 10  (2*ln(2200) = 15.39, clamped)
--   NetheriteScrap  minecraft:netherite_scrap  60 / 110      ->  4840 / 24200    8 -> 10  (2*ln(4840) = 16.97, clamped)
--
-- Cobblestone is category 'BuildingBlock'; the other ten are 'Material'.

-- shop_listings: sell_price / buy_price.
UPDATE shop_listings SET sell_price = 4, buy_price = 10
    WHERE game_id = 'minecraft' AND subcategory = 'Cobblestone' AND sell_price = 1 AND buy_price = 3;
UPDATE shop_listings SET sell_price = 36, buy_price = 74
    WHERE game_id = 'minecraft' AND subcategory = 'OakLog' AND sell_price = 2 AND buy_price = 5;
UPDATE shop_listings SET sell_price = 35, buy_price = 72
    WHERE game_id = 'minecraft' AND subcategory = 'Coal' AND sell_price = 3 AND buy_price = 7;
UPDATE shop_listings SET sell_price = 51, buy_price = 104
    WHERE game_id = 'minecraft' AND subcategory = 'CopperIngot' AND sell_price = 4 AND buy_price = 9;
UPDATE shop_listings SET sell_price = 13, buy_price = 28
    WHERE game_id = 'minecraft' AND subcategory = 'Redstone' AND sell_price = 4 AND buy_price = 9;
UPDATE shop_listings SET sell_price = 53, buy_price = 106
    WHERE game_id = 'minecraft' AND subcategory = 'LapisLazuli' AND sell_price = 5 AND buy_price = 11;
UPDATE shop_listings SET sell_price = 73, buy_price = 148
    WHERE game_id = 'minecraft' AND subcategory = 'IronIngot' AND sell_price = 6 AND buy_price = 13;
UPDATE shop_listings SET sell_price = 235, buy_price = 708
    WHERE game_id = 'minecraft' AND subcategory = 'GoldIngot' AND sell_price = 8 AND buy_price = 17;
UPDATE shop_listings SET sell_price = 220, buy_price = 660
    WHERE game_id = 'minecraft' AND subcategory = 'Emerald' AND sell_price = 15 AND buy_price = 30;
UPDATE shop_listings SET sell_price = 2200, buy_price = 11000
    WHERE game_id = 'minecraft' AND subcategory = 'Diamond' AND sell_price = 25 AND buy_price = 50;
UPDATE shop_listings SET sell_price = 4840, buy_price = 24200
    WHERE game_id = 'minecraft' AND subcategory = 'NetheriteScrap' AND sell_price = 60 AND buy_price = 110;

-- game_item_mappings: base_tier.
UPDATE game_item_mappings SET base_tier = 2
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:cobblestone' AND base_tier = 1;
UPDATE game_item_mappings SET base_tier = 7
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:oak_log' AND base_tier = 1;
UPDATE game_item_mappings SET base_tier = 7
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:coal' AND base_tier = 2;
UPDATE game_item_mappings SET base_tier = 7
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:copper_ingot' AND base_tier = 2;
UPDATE game_item_mappings SET base_tier = 5
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:redstone' AND base_tier = 3;
UPDATE game_item_mappings SET base_tier = 7
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:lapis_lazuli' AND base_tier = 3;
UPDATE game_item_mappings SET base_tier = 8
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:iron_ingot' AND base_tier = 3;
UPDATE game_item_mappings SET base_tier = 10
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:gold_ingot' AND base_tier = 3;
UPDATE game_item_mappings SET base_tier = 10
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:emerald' AND base_tier = 5;
UPDATE game_item_mappings SET base_tier = 10
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:diamond' AND base_tier = 6;
UPDATE game_item_mappings SET base_tier = 10
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:netherite_scrap' AND base_tier = 8;

-- +goose Down
-- Reverse of the Up section: restore the 00003 hand-picked prices and tiers,
-- with the guards inverted. A row is only reverted while it is still at the
-- value this migration's Up section set; a row an admin has retuned since
-- (to anything else) is left alone, for the same reason the Up guard exists.
-- The old values restored here are the ones tabulated in the Up header.

-- shop_listings: sell_price / buy_price.
UPDATE shop_listings SET sell_price = 1, buy_price = 3
    WHERE game_id = 'minecraft' AND subcategory = 'Cobblestone' AND sell_price = 4 AND buy_price = 10;
UPDATE shop_listings SET sell_price = 2, buy_price = 5
    WHERE game_id = 'minecraft' AND subcategory = 'OakLog' AND sell_price = 36 AND buy_price = 74;
UPDATE shop_listings SET sell_price = 3, buy_price = 7
    WHERE game_id = 'minecraft' AND subcategory = 'Coal' AND sell_price = 35 AND buy_price = 72;
UPDATE shop_listings SET sell_price = 4, buy_price = 9
    WHERE game_id = 'minecraft' AND subcategory = 'CopperIngot' AND sell_price = 51 AND buy_price = 104;
UPDATE shop_listings SET sell_price = 4, buy_price = 9
    WHERE game_id = 'minecraft' AND subcategory = 'Redstone' AND sell_price = 13 AND buy_price = 28;
UPDATE shop_listings SET sell_price = 5, buy_price = 11
    WHERE game_id = 'minecraft' AND subcategory = 'LapisLazuli' AND sell_price = 53 AND buy_price = 106;
UPDATE shop_listings SET sell_price = 6, buy_price = 13
    WHERE game_id = 'minecraft' AND subcategory = 'IronIngot' AND sell_price = 73 AND buy_price = 148;
UPDATE shop_listings SET sell_price = 8, buy_price = 17
    WHERE game_id = 'minecraft' AND subcategory = 'GoldIngot' AND sell_price = 235 AND buy_price = 708;
UPDATE shop_listings SET sell_price = 15, buy_price = 30
    WHERE game_id = 'minecraft' AND subcategory = 'Emerald' AND sell_price = 220 AND buy_price = 660;
UPDATE shop_listings SET sell_price = 25, buy_price = 50
    WHERE game_id = 'minecraft' AND subcategory = 'Diamond' AND sell_price = 2200 AND buy_price = 11000;
UPDATE shop_listings SET sell_price = 60, buy_price = 110
    WHERE game_id = 'minecraft' AND subcategory = 'NetheriteScrap' AND sell_price = 4840 AND buy_price = 24200;

-- game_item_mappings: base_tier.
UPDATE game_item_mappings SET base_tier = 1
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:cobblestone' AND base_tier = 2;
UPDATE game_item_mappings SET base_tier = 1
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:oak_log' AND base_tier = 7;
UPDATE game_item_mappings SET base_tier = 2
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:coal' AND base_tier = 7;
UPDATE game_item_mappings SET base_tier = 2
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:copper_ingot' AND base_tier = 7;
UPDATE game_item_mappings SET base_tier = 3
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:redstone' AND base_tier = 5;
UPDATE game_item_mappings SET base_tier = 3
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:lapis_lazuli' AND base_tier = 7;
UPDATE game_item_mappings SET base_tier = 3
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:iron_ingot' AND base_tier = 8;
UPDATE game_item_mappings SET base_tier = 3
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:gold_ingot' AND base_tier = 10;
UPDATE game_item_mappings SET base_tier = 5
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:emerald' AND base_tier = 10;
UPDATE game_item_mappings SET base_tier = 6
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:diamond' AND base_tier = 10;
UPDATE game_item_mappings SET base_tier = 8
    WHERE game_id = 'minecraft' AND native_item_id = 'minecraft:netherite_scrap' AND base_tier = 10;
