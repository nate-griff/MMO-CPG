-- +goose Up
CREATE TABLE adapter_tokens (
    token_hash TEXT PRIMARY KEY,
    player_id TEXT NOT NULL REFERENCES players(id),
    label TEXT NOT NULL DEFAULT '',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_used_at TIMESTAMP,
    revoked_at TIMESTAMP
);
CREATE INDEX adapter_tokens_player_idx ON adapter_tokens(player_id);

CREATE TABLE device_links (
    code TEXT PRIMARY KEY,
    player_id TEXT REFERENCES players(id),
    status TEXT NOT NULL DEFAULT 'Pending',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMP NOT NULL
);

CREATE TABLE game_item_mappings (
    id TEXT PRIMARY KEY,
    game_id TEXT NOT NULL,
    native_item_id TEXT NOT NULL,
    category TEXT NOT NULL,
    subcategory TEXT NOT NULL,
    base_tier INTEGER NOT NULL,
    material TEXT,
    element TEXT,
    max_durability INTEGER,
    UNIQUE(game_id, native_item_id)
);
CREATE UNIQUE INDEX game_item_mappings_reverse_idx
    ON game_item_mappings(game_id, category, subcategory, COALESCE(material, ''));

CREATE TABLE shop_listings (
    id TEXT PRIMARY KEY,
    game_id TEXT NOT NULL,
    category TEXT NOT NULL,
    subcategory TEXT NOT NULL,
    sell_price INTEGER NOT NULL CHECK (sell_price >= 0),
    buy_price INTEGER NOT NULL CHECK (buy_price > sell_price AND buy_price >= 0),
    UNIQUE(game_id, subcategory)
);

INSERT INTO import_rules (id, game_id, category, allowed, max_tier) VALUES
    (lower(hex(randomblob(16))), 'minecraft', 'Weapon', 1, 10),
    (lower(hex(randomblob(16))), 'minecraft', 'Tool', 1, 10),
    (lower(hex(randomblob(16))), 'minecraft', 'Armor', 1, 10),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 1, 10),
    (lower(hex(randomblob(16))), 'minecraft', 'BuildingBlock', 1, 10);

-- Tools + weapons: base_tier follows Minecraft's real tech ladder (gold
-- intentionally below iron — low durability/high speed, not a naive rarity
-- ordering). max_durability values are vanilla Java Edition constants.
INSERT INTO game_item_mappings (id, game_id, native_item_id, category, subcategory, base_tier, material, max_durability) VALUES
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:wooden_sword', 'Weapon', 'Sword', 1, 'Wood', 59),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:stone_sword', 'Weapon', 'Sword', 2, 'Stone', 131),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:golden_sword', 'Weapon', 'Sword', 3, 'Gold', 32),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:iron_sword', 'Weapon', 'Sword', 4, 'Iron', 250),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:diamond_sword', 'Weapon', 'Sword', 7, 'Diamond', 1561),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:netherite_sword', 'Weapon', 'Sword', 9, 'Netherite', 2031),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:wooden_pickaxe', 'Tool', 'Pickaxe', 1, 'Wood', 59),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:stone_pickaxe', 'Tool', 'Pickaxe', 2, 'Stone', 131),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:golden_pickaxe', 'Tool', 'Pickaxe', 3, 'Gold', 32),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:iron_pickaxe', 'Tool', 'Pickaxe', 4, 'Iron', 250),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:diamond_pickaxe', 'Tool', 'Pickaxe', 7, 'Diamond', 1561),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:netherite_pickaxe', 'Tool', 'Pickaxe', 9, 'Netherite', 2031),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:wooden_axe', 'Tool', 'Axe', 1, 'Wood', 59),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:stone_axe', 'Tool', 'Axe', 2, 'Stone', 131),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:golden_axe', 'Tool', 'Axe', 3, 'Gold', 32),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:iron_axe', 'Tool', 'Axe', 4, 'Iron', 250),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:diamond_axe', 'Tool', 'Axe', 7, 'Diamond', 1561),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:netherite_axe', 'Tool', 'Axe', 9, 'Netherite', 2031),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:wooden_shovel', 'Tool', 'Shovel', 1, 'Wood', 59),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:stone_shovel', 'Tool', 'Shovel', 2, 'Stone', 131),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:golden_shovel', 'Tool', 'Shovel', 3, 'Gold', 32),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:iron_shovel', 'Tool', 'Shovel', 4, 'Iron', 250),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:diamond_shovel', 'Tool', 'Shovel', 7, 'Diamond', 1561),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:netherite_shovel', 'Tool', 'Shovel', 9, 'Netherite', 2031),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:wooden_hoe', 'Tool', 'Hoe', 1, 'Wood', 59),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:stone_hoe', 'Tool', 'Hoe', 2, 'Stone', 131),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:golden_hoe', 'Tool', 'Hoe', 3, 'Gold', 32),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:iron_hoe', 'Tool', 'Hoe', 4, 'Iron', 250),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:diamond_hoe', 'Tool', 'Hoe', 7, 'Diamond', 1561),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:netherite_hoe', 'Tool', 'Hoe', 9, 'Netherite', 2031);

-- Armor: same ladder, 4 slots.
-- Note: uses positional column1..column5 rather than a named column list
-- (`AS v(col1, col2, ...)`) because the SQLite version bundled with this
-- project's driver (modernc.org/sqlite, sqlite 3.53.3) does not support
-- column-aliasing a VALUES table constructor — it raises a syntax error
-- on the parenthesized column list. Positional refs are equivalent here.
INSERT INTO game_item_mappings (id, game_id, native_item_id, category, subcategory, base_tier, material, max_durability)
SELECT lower(hex(randomblob(16))), 'minecraft', column1, 'Armor', column2, column3, column4, column5
FROM (VALUES
    ('minecraft:leather_helmet', 'Helmet', 1, 'Leather', 55),
    ('minecraft:leather_chestplate', 'Chestplate', 1, 'Leather', 80),
    ('minecraft:leather_leggings', 'Leggings', 1, 'Leather', 75),
    ('minecraft:leather_boots', 'Boots', 1, 'Leather', 65),
    ('minecraft:golden_helmet', 'Helmet', 3, 'Gold', 77),
    ('minecraft:golden_chestplate', 'Chestplate', 3, 'Gold', 112),
    ('minecraft:golden_leggings', 'Leggings', 3, 'Gold', 105),
    ('minecraft:golden_boots', 'Boots', 3, 'Gold', 91),
    ('minecraft:iron_helmet', 'Helmet', 4, 'Iron', 165),
    ('minecraft:iron_chestplate', 'Chestplate', 4, 'Iron', 240),
    ('minecraft:iron_leggings', 'Leggings', 4, 'Iron', 225),
    ('minecraft:iron_boots', 'Boots', 4, 'Iron', 195),
    ('minecraft:diamond_helmet', 'Helmet', 7, 'Diamond', 363),
    ('minecraft:diamond_chestplate', 'Chestplate', 7, 'Diamond', 528),
    ('minecraft:diamond_leggings', 'Leggings', 7, 'Diamond', 495),
    ('minecraft:diamond_boots', 'Boots', 7, 'Diamond', 429),
    ('minecraft:netherite_helmet', 'Helmet', 9, 'Netherite', 407),
    ('minecraft:netherite_chestplate', 'Chestplate', 9, 'Netherite', 592),
    ('minecraft:netherite_leggings', 'Leggings', 9, 'Netherite', 555),
    ('minecraft:netherite_boots', 'Boots', 9, 'Netherite', 481)
) AS v;

-- Materials / building blocks: no durability, coarser rarity-based tier.
-- subcategory doubles as the shop's item key (see shop_listings below).
INSERT INTO game_item_mappings (id, game_id, native_item_id, category, subcategory, base_tier) VALUES
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:cobblestone', 'BuildingBlock', 'Cobblestone', 1),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:oak_log', 'Material', 'OakLog', 1),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:coal', 'Material', 'Coal', 2),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:copper_ingot', 'Material', 'CopperIngot', 2),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:redstone', 'Material', 'Redstone', 3),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:lapis_lazuli', 'Material', 'LapisLazuli', 3),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:iron_ingot', 'Material', 'IronIngot', 3),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:gold_ingot', 'Material', 'GoldIngot', 3),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:emerald', 'Material', 'Emerald', 5),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:diamond', 'Material', 'Diamond', 6),
    (lower(hex(randomblob(16))), 'minecraft', 'minecraft:netherite_scrap', 'Material', 'NetheriteScrap', 8);

-- Resource shop defaults (illustrative, admin-tunable — see Decisions/Economy).
INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price) VALUES
    (lower(hex(randomblob(16))), 'minecraft', 'BuildingBlock', 'Cobblestone', 1, 3),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'OakLog', 2, 5),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'Coal', 3, 7),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'CopperIngot', 4, 9),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'Redstone', 4, 9),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'LapisLazuli', 5, 11),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'IronIngot', 6, 13),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'GoldIngot', 8, 17),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'Emerald', 15, 30),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'Diamond', 25, 50),
    (lower(hex(randomblob(16))), 'minecraft', 'Material', 'NetheriteScrap', 60, 110);

-- +goose Down
DROP TABLE shop_listings;
DROP TABLE game_item_mappings;
DROP TABLE device_links;
DROP TABLE adapter_tokens;
DELETE FROM import_rules WHERE game_id = 'minecraft';
