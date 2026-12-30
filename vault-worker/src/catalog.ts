// The game item catalogs, and the shared list of names they point into.
import type { Db } from "./db";

export interface Mapping {
  id: string;
  game_id: string;
  native_item_id: string;
  category: string;
  subcategory: string;
  base_tier: number;
  /** '' for none. */
  material: string;
  element: string | null;
  max_durability: number | null;
}

export function forwardLookup(db: Db, gameId: string, nativeItemId: string): Mapping | undefined {
  return db.first<Mapping>("SELECT * FROM game_item_mappings WHERE game_id = ? AND native_item_id = ?", gameId, nativeItemId);
}

export function reverseLookup(
  db: Db,
  gameId: string,
  category: string,
  subcategory: string,
  material: string | null | undefined,
): Mapping | undefined {
  return db.first<Mapping>(
    `SELECT * FROM game_item_mappings
     WHERE game_id = ? AND category = ? AND subcategory = ? AND material = ?`,
    gameId,
    category,
    subcategory,
    material || "",
  );
}

/** One name in the shared list. */
export interface ItemName {
  category: string;
  subcategory: string;
  /** '' for none. */
  material: string;
}

const fold = (name: string) => name.toLowerCase().replace(/[^\p{L}\p{N}]/gu, "");

/** The same word written two ways. */
const respelled = (a: string, b: string) => a !== b && fold(a) === fold(b);

/**
 * Whether `name` can join the list: no part of it is another part of the list
 * spelled differently, and a subcategory has one category, because the shop
 * and its cross-game price check know a resource by its subcategory.
 */
function clash(list: ItemName[], name: ItemName): ItemName | undefined {
  return list.find(
    (other) =>
      respelled(other.category, name.category) ||
      respelled(other.material, name.material) ||
      respelled(other.subcategory, name.subcategory) ||
      (other.subcategory === name.subcategory && other.category !== name.category),
  );
}

/**
 * The shared list, ready to take the names a save brings. The returned function
 * adds a name unless it is there, and answers the listed name it clashes with,
 * having added nothing. `inUse` says the game already had this name, so it is
 * taken as it is: an upgraded vault may hold names that disagree.
 */
export function sharedList(db: Db): (name: ItemName, inUse: boolean) => ItemName | undefined {
  const list = db.all<ItemName>("SELECT category, subcategory, material FROM item_types");
  return (name, inUse) => {
    const same = (other: ItemName) =>
      other.category === name.category && other.subcategory === name.subcategory && other.material === name.material;
    if (list.some(same)) return undefined;
    const other = inUse ? undefined : clash(list, name);
    if (other) return other;
    db.run("INSERT INTO item_types (category, subcategory, material) VALUES (?, ?, ?)", name.category, name.subcategory, name.material);
    list.push(name);
    return undefined;
  };
}

/** Drops the names that no catalog, price or vault item uses any more, so that a mistake can be corrected. */
export function pruneSharedList(db: Db): void {
  db.run(
    `DELETE FROM item_types WHERE
       (category, subcategory, material) NOT IN (SELECT category, subcategory, material FROM game_item_mappings)
       AND (category, subcategory, material) NOT IN (SELECT category, subcategory, COALESCE(material, '') FROM canonical_items)
       AND (category, subcategory) NOT IN (SELECT category, subcategory FROM shop_listings)`,
  );
}
