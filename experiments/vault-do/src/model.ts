export interface ItemRow {
  id: string;
  owner_id: string;
  category: string;
  subcategory: string;
  tier: number;
  material: string | null;
  element?: string | null;
  stats_json: string;
  quantity: number;
  origin_game: string;
  origin_item_id: string;
  tags_json: string;
  vault_state: string;
  vouched_by: string;
}

export interface SessionRow {
  id: string;
  player_id: string;
  game_id: string;
  item_ids_json: string;
  started_at: string;
  last_heartbeat_at: string | null;
  ended_at: string | null;
  status: string;
  claim_id: string | null;
}

export interface RuleRow {
  id: string;
  category: string;
  allowed: number;
  subcategory_allowlist_json: string | null;
  subcategory_denylist_json: string | null;
  max_tier: number | null;
}

export interface Stats {
  power?: number;
  durability?: number;
  defense?: number;
}

export interface Item {
  id: string;
  ownerId: string;
  category: string;
  subcategory: string;
  tier: number;
  material?: string;
  element?: string;
  stats: Stats;
  quantity: number;
  originGame: string;
  originItemId: string;
  tags: string[];
  vaultState: string;
  vouchedBy: string;
}

export function parseStats(row: ItemRow): Stats {
  const raw = JSON.parse(row.stats_json) as Record<string, unknown> | null;
  const stats: Stats = {};
  for (const key of ["power", "durability", "defense"] as const) {
    const value = raw?.[key];
    if (value === undefined || value === null) continue;
    if (typeof value !== "number") throw new Error(`parsing stats_json for item ${row.id}`);
    stats[key] = value;
  }
  return stats;
}

export function toItem(row: ItemRow): Item {
  return {
    id: row.id,
    ownerId: row.owner_id,
    category: row.category,
    subcategory: row.subcategory,
    tier: row.tier,
    material: row.material || undefined,
    element: row.element || undefined,
    stats: parseStats(row),
    quantity: row.quantity,
    originGame: row.origin_game,
    originItemId: row.origin_item_id,
    tags: (JSON.parse(row.tags_json) as string[] | null) ?? [],
    vaultState: row.vault_state,
    vouchedBy: row.vouched_by,
  };
}
