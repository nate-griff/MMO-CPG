-- +goose Up
-- One list of item names that every game's catalog points into, instead of
-- each catalog spelling its own. Base tier and durability stay per game.
CREATE TABLE item_types (
    category TEXT NOT NULL,
    subcategory TEXT NOT NULL,
    material TEXT NOT NULL DEFAULT '',
    PRIMARY KEY (category, subcategory, material)
);

-- Every name in use goes in as it is spelled, so nothing changes meaning.
-- Items can outlive the catalog row they came from, and a price can have none.
INSERT OR IGNORE INTO item_types (category, subcategory, material)
    SELECT category, subcategory, COALESCE(material, '') FROM game_item_mappings;
INSERT OR IGNORE INTO item_types (category, subcategory, material)
    SELECT category, subcategory, COALESCE(material, '') FROM canonical_items;
INSERT INTO item_types (category, subcategory)
    SELECT DISTINCT category, subcategory FROM shop_listings l
    WHERE NOT EXISTS (SELECT 1 FROM item_types t WHERE t.category = l.category AND t.subcategory = l.subcategory);

-- SQLite adds a foreign key only by rebuilding the table. No material is '',
-- not NULL, because a key with a NULL in it is not checked.
CREATE TABLE game_item_mappings_new (
    id TEXT PRIMARY KEY,
    game_id TEXT NOT NULL,
    native_item_id TEXT NOT NULL,
    category TEXT NOT NULL,
    subcategory TEXT NOT NULL,
    base_tier INTEGER NOT NULL,
    material TEXT NOT NULL DEFAULT '',
    element TEXT,
    max_durability INTEGER,
    UNIQUE(game_id, native_item_id),
    FOREIGN KEY (category, subcategory, material) REFERENCES item_types (category, subcategory, material)
);

INSERT INTO game_item_mappings_new
    (id, game_id, native_item_id, category, subcategory, base_tier, material, element, max_durability)
    SELECT id, game_id, native_item_id, category, subcategory, base_tier, COALESCE(material, ''), element, max_durability
    FROM game_item_mappings;

DROP TABLE game_item_mappings;

ALTER TABLE game_item_mappings_new RENAME TO game_item_mappings;

-- One native id per name in each game, so that a claim has one item to give.
CREATE UNIQUE INDEX game_item_mappings_reverse_idx
    ON game_item_mappings (game_id, category, subcategory, material);

-- +goose Down
CREATE TABLE game_item_mappings_old (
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
INSERT INTO game_item_mappings_old
    (id, game_id, native_item_id, category, subcategory, base_tier, material, element, max_durability)
    SELECT id, game_id, native_item_id, category, subcategory, base_tier, NULLIF(material, ''), element, max_durability
    FROM game_item_mappings;
DROP TABLE game_item_mappings;
ALTER TABLE game_item_mappings_old RENAME TO game_item_mappings;
CREATE UNIQUE INDEX game_item_mappings_reverse_idx
    ON game_item_mappings (game_id, category, subcategory, COALESCE(material, ''));
DROP TABLE item_types;
