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

export interface LockedItem {
  id: string;
  ownerId: string;
  ownerUsername: string;
  category: string;
  subcategory: string;
  material?: string;
  quantity: number;
  originGame: string;
  sessionId?: string;
}

export type LockedItemAction = "return" | "discard";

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

// AdminUnauthenticatedError marks a 401 from the admin API specifically --
// distinct from AdminAccessDeniedError's 403. RequireSession runs before
// RequireAdmin in the admin router's middleware chain, so a request with no
// session at all (never logged in, or a session that expired) fails with a
// 401 before RequireAdmin ever gets a chance to check for admin access.
// AdminView needs to tell these apart: a 401 means "please log in", not
// "you're logged in but not an admin".
export class AdminUnauthenticatedError extends Error {
  constructor() {
    super("Please log in.");
    this.name = "AdminUnauthenticatedError";
  }
}

// adminFetch issues a credentialed same-origin request to the admin router.
// This bundle is only ever served BY that same admin router (see
// dashboard/admin.html + src/admin-main.tsx, and
// vault/internal/api/admin.go's static fallback) -- unlike the original
// cross-port design this replaces, there's no separate origin to discover
// or reach across, so a plain relative-path fetch is all that's needed,
// the same shape api.ts already uses for the player API. credentials:
// "include" is still required since the admin routes are session-gated.
async function adminFetch(path: string, init?: RequestInit): Promise<Response> {
  return fetch(path, { ...init, credentials: "include" });
}

// checkAdminResponse turns a 403 into AdminAccessDeniedError and a 401 into
// AdminUnauthenticatedError so callers (AdminView) can show "you don't have
// admin access" or "please log in" instead of a generic error, then returns
// the response unchanged for the ok/other-error checks every function below
// already does the same way api.ts's other calls do.
function checkAdminResponse(res: Response): Response {
  if (res.status === 403) throw new AdminAccessDeniedError();
  if (res.status === 401) throw new AdminUnauthenticatedError();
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

export async function getLockedItems(): Promise<LockedItem[]> {
  const res = checkAdminResponse(await adminFetch("/admin/locked-items"));
  if (!res.ok) throw new Error(await errorMessage(res, `GET locked-items failed: ${res.status}`));
  return res.json();
}

export async function resolveLockedItem(id: string, action: LockedItemAction): Promise<void> {
  const res = checkAdminResponse(
    await adminFetch(`/admin/locked-items/${encodeURIComponent(id)}/resolve`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ action }),
    }),
  );
  if (!res.ok) throw new Error(await errorMessage(res, `POST resolve locked item failed: ${res.status}`));
}
