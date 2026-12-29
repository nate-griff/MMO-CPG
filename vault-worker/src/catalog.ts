// The game item catalog (Go's internal/catalog).
import type { Db } from "./db";

export interface Mapping {
  id: string;
  game_id: string;
  native_item_id: string;
  category: string;
  subcategory: string;
  base_tier: number;
  material: string | null;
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
     WHERE game_id = ? AND category = ? AND subcategory = ? AND COALESCE(material, '') = COALESCE(?, '')`,
    gameId,
    category,
    subcategory,
    material || null,
  );
}
