export interface Player {
  id: string;
  username: string;
  avatarUrl?: string;
}

export interface Stats {
  power?: number;
  durability?: number;
  defense?: number;
}

export interface CanonicalItem {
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
}

export async function getMe(): Promise<Player | null> {
  const res = await fetch("/api/players/me", { credentials: "include" });
  if (res.status === 401) return null;
  if (!res.ok) throw new Error(`GET /api/players/me failed: ${res.status}`);
  return res.json();
}

export async function getMyItems(): Promise<CanonicalItem[]> {
  const res = await fetch("/api/players/me/items", { credentials: "include" });
  if (!res.ok) throw new Error(`GET /api/players/me/items failed: ${res.status}`);
  return res.json();
}
