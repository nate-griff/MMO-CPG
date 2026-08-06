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

export interface Wallet {
  balance: number;
}

export interface VaultCapacity {
  slots: number;
  used: number;
  nextBandCost: number;
  atMax: boolean;
  slotsPerBand: number;
}

export async function getWallet(): Promise<Wallet> {
  const res = await fetch("/api/players/me/wallet", { credentials: "include" });
  if (!res.ok) throw new Error(`GET /api/players/me/wallet failed: ${res.status}`);
  return res.json();
}

export async function getVaultCapacity(): Promise<VaultCapacity> {
  const res = await fetch("/api/players/me/vault-capacity", { credentials: "include" });
  if (!res.ok) throw new Error(`GET /api/players/me/vault-capacity failed: ${res.status}`);
  return res.json();
}

export async function purchaseSlots(): Promise<{
  slots: number;
  used: number;
  balance: number;
}> {
  const res = await fetch("/api/players/me/vault-capacity/purchase", {
    method: "POST",
    credentials: "include",
  });
  if (!res.ok) {
    const message = await res.text();
    throw new Error(message || `POST purchase failed: ${res.status}`);
  }
  return res.json();
}

export async function linkDevice(code: string): Promise<void> {
  const res = await fetch("/api/players/me/link-device", {
    method: "POST",
    credentials: "include",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ code }),
  });
  if (!res.ok) {
    const message = await res.text();
    throw new Error(message || `POST link-device failed: ${res.status}`);
  }
}

export interface EligibilityResult {
  itemId: string;
  eligible: boolean;
  reason?: string;
}

export async function getEligibility(gameId: string): Promise<EligibilityResult[]> {
  const res = await fetch(`/api/games/${gameId}/eligibility`, { method: "POST", credentials: "include" });
  if (!res.ok) throw new Error(`POST eligibility failed: ${res.status}`);
  return res.json();
}

export async function createSession(gameId: string, itemIds: string[]): Promise<{ id: string }> {
  const res = await fetch("/api/sessions", {
    method: "POST",
    credentials: "include",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ gameId, itemIds }),
  });
  if (!res.ok) {
    const message = await res.text();
    throw new Error(message || `POST sessions failed: ${res.status}`);
  }
  return res.json();
}

export interface ShopListing {
  category: string;
  subcategory: string;
  sellPrice: number;
  buyPrice: number;
}

export async function getShopListing(gameId: string): Promise<ShopListing[]> {
  const res = await fetch(`/api/shop/${gameId}`, { credentials: "include" });
  if (!res.ok) throw new Error(`GET shop failed: ${res.status}`);
  return res.json();
}

async function shopTransact(
  path: string,
  subcategory: string,
  quantity: number,
): Promise<{ balance: number }> {
  const res = await fetch(path, {
    method: "POST",
    credentials: "include",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ subcategory, quantity }),
  });
  if (!res.ok) {
    const message = await res.text();
    throw new Error(message || `POST ${path} failed: ${res.status}`);
  }
  return res.json();
}

export function buyShopItem(
  gameId: string,
  subcategory: string,
  quantity: number,
): Promise<{ balance: number }> {
  return shopTransact(`/api/shop/${gameId}/buy`, subcategory, quantity);
}

export function sellShopItem(
  gameId: string,
  subcategory: string,
  quantity: number,
): Promise<{ balance: number }> {
  return shopTransact(`/api/shop/${gameId}/sell`, subcategory, quantity);
}
