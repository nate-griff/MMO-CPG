import type { ShopListing } from "./api";

export interface EconomyConfig {
  startingSlots: number;
  slotsPerBand: number;
  bandBaseCost: number;
  bandGrowthPercent: number;
  maxSlots: number;
}

export interface GameItemMapping {
  nativeItemId: string;
  category: string;
  subcategory: string;
  baseTier: number;
  material?: string;
  element?: string;
  maxDurability?: number | null;
}

// AdminAccessDeniedError marks a 403 from the admin API specifically, the
// same way getMe() in api.ts treats a 401 as "logged out" rather than as a
// generic error: the nav button that opens the admin view isn't gated on a
// separate "am I admin" pre-check (there's no cheap way to know that without
// calling an admin endpoint anyway), so AdminView attempts the load on mount
// and needs to tell "you're not an admin" apart from "something broke".
export class AdminAccessDeniedError extends Error {
  constructor() {
    super("You don't have admin access.");
    this.name = "AdminAccessDeniedError";
  }
}

// The SPA is a static build embedded into the vault binary, and ADMIN_PORT
// is operator-configurable, so the admin listener's base URL can't be known
// at build time -- it's fetched once from the player-facing port (which the
// SPA is same-origin with) and cached for the page's lifetime. A failed
// fetch clears the cache so a later retry (e.g. after transient network
// trouble) doesn't replay the same rejection forever.
let cachedAdminBaseUrl: Promise<string> | null = null;

async function fetchAdminBaseUrl(): Promise<string> {
  const res = await fetch("/api/admin-port", { credentials: "include" });
  if (!res.ok) throw new Error(`GET /api/admin-port failed: ${res.status}`);
  const { port } = (await res.json()) as { port: string };
  return `${window.location.protocol}//${window.location.hostname}:${port}`;
}

function getAdminBaseUrl(): Promise<string> {
  if (!cachedAdminBaseUrl) {
    cachedAdminBaseUrl = fetchAdminBaseUrl().catch((err: unknown) => {
      cachedAdminBaseUrl = null;
      throw err;
    });
  }
  return cachedAdminBaseUrl;
}

// adminFetch issues a credentialed cross-origin request to the admin
// listener. credentials: "include" is required here (same as every call in
// api.ts) because the admin routes are session-gated -- and it's exactly
// what the vault's CORS middleware (see vault/internal/api/admincors.go)
// exists to allow for this one specific origin.
async function adminFetch(path: string, init?: RequestInit): Promise<Response> {
  const base = await getAdminBaseUrl();
  return fetch(`${base}${path}`, { ...init, credentials: "include" });
}

// checkAdminResponse turns a 403 into AdminAccessDeniedError so callers
// (AdminView) can show "you don't have admin access" instead of a generic
// error, then returns the response unchanged for the ok/other-error checks
// every function below already does the same way api.ts's other calls do.
function checkAdminResponse(res: Response): Response {
  if (res.status === 403) throw new AdminAccessDeniedError();
  return res;
}

async function errorMessage(res: Response, fallback: string): Promise<string> {
  const message = await res.text();
  return message || fallback;
}

export async function getEconomyConfig(): Promise<EconomyConfig> {
  const res = checkAdminResponse(await adminFetch("/admin/economy-config"));
  if (!res.ok) throw new Error(await errorMessage(res, `GET economy-config failed: ${res.status}`));
  return res.json();
}

export async function putEconomyConfig(config: EconomyConfig): Promise<EconomyConfig> {
  const res = checkAdminResponse(
    await adminFetch("/admin/economy-config", {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(config),
    }),
  );
  if (!res.ok) throw new Error(await errorMessage(res, `PUT economy-config failed: ${res.status}`));
  return res.json();
}

export async function getAdminShopListings(gameId: string): Promise<ShopListing[]> {
  const res = checkAdminResponse(await adminFetch(`/admin/shop/${gameId}`));
  if (!res.ok) throw new Error(await errorMessage(res, `GET admin shop failed: ${res.status}`));
  return res.json();
}

export async function putAdminShopListings(gameId: string, listings: ShopListing[]): Promise<void> {
  const res = checkAdminResponse(
    await adminFetch(`/admin/shop/${gameId}`, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(listings),
    }),
  );
  if (!res.ok) throw new Error(await errorMessage(res, `PUT admin shop failed: ${res.status}`));
}

export async function getGameItemMappings(gameId: string): Promise<GameItemMapping[]> {
  const res = checkAdminResponse(await adminFetch(`/admin/game-item-mappings/${gameId}`));
  if (!res.ok) throw new Error(await errorMessage(res, `GET game-item-mappings failed: ${res.status}`));
  return res.json();
}

export async function putGameItemMappings(gameId: string, mappings: GameItemMapping[]): Promise<void> {
  const res = checkAdminResponse(
    await adminFetch(`/admin/game-item-mappings/${gameId}`, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(mappings),
    }),
  );
  if (!res.ok) throw new Error(await errorMessage(res, `PUT game-item-mappings failed: ${res.status}`));
}

// Exposed for tests only, so a failed admin-port fetch in one test doesn't
// leak a cached rejection into the next.
export function _resetAdminBaseUrlCacheForTests(): void {
  cachedAdminBaseUrl = null;
}
