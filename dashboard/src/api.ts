import { makePasskey } from "./passkey";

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

// unauthorizedHandler is a single registered callback that apiFetch invokes
// whenever any request comes back 401 — this codebase has no Context/Redux
// for a plain module like this to reach into React state with, so App
// registers a handler (via setUnauthorizedHandler) that drops it back to the
// login screen. Defaults to a no-op so apiFetch never has to null-check it.
let unauthorizedHandler: () => void = () => {};

export function setUnauthorizedHandler(handler: () => void): void {
  unauthorizedHandler = handler;
}

// apiFetch is the shared entry point every exported call below routes
// through (getMe excepted — see its own comment). A 401 means the session
// expired mid-use, so on top of returning the response normally — each call
// site's own `if (!res.ok) throw ...` keeps working exactly as before — it
// also notifies the registered unauthorized handler as an additive side
// effect.
async function apiFetch(path: string, init?: RequestInit): Promise<Response> {
  const res = await fetch(path, { credentials: "include", ...init });
  if (res.status === 401) unauthorizedHandler();
  return res;
}

// getMe() deliberately does NOT route through apiFetch: a 401 here is the
// normal "not logged in yet" signal on initial load, not a surprise
// mid-session expiry, and returning null (rather than notifying/throwing)
// already correctly drives the login screen.
export async function getMe(): Promise<Player | null> {
  const res = await fetch("/api/players/me", { credentials: "include" });
  if (res.status === 401) return null;
  if (!res.ok) throw new Error(`GET /api/players/me failed: ${res.status}`);
  return res.json();
}

export async function getMyItems(): Promise<CanonicalItem[]> {
  const res = await apiFetch("/api/players/me/items");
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
  const res = await apiFetch("/api/players/me/wallet");
  if (!res.ok) throw new Error(`GET /api/players/me/wallet failed: ${res.status}`);
  return res.json();
}

export async function getVaultCapacity(): Promise<VaultCapacity> {
  const res = await apiFetch("/api/players/me/vault-capacity");
  if (!res.ok) throw new Error(`GET /api/players/me/vault-capacity failed: ${res.status}`);
  return res.json();
}

export async function purchaseSlots(): Promise<{
  slots: number;
  used: number;
  balance: number;
}> {
  const res = await apiFetch("/api/players/me/vault-capacity/purchase", {
    method: "POST",
  });
  if (!res.ok) {
    const message = await res.text();
    throw new Error(message || `POST purchase failed: ${res.status}`);
  }
  return res.json();
}

/** What a link code would approve. Only a game server's code names a server. */
export type LinkPreview =
  | { kind: "client"; gameId: string }
  | {
      kind: "server";
      gameId: string;
      serverId: string;
      serverName: string;
      subjectId: string;
      subjectName: string;
    };

export async function previewLink(code: string): Promise<LinkPreview> {
  const res = await apiFetch("/api/players/me/link-device/preview", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ code }),
  });
  if (!res.ok) {
    const message = await res.text();
    throw new Error(message || `POST link-device/preview failed: ${res.status}`);
  }
  return res.json();
}

/** Approves a code. For a game server's, it sends back the server and account the player was shown. */
export async function linkDevice(code: string, preview: LinkPreview): Promise<void> {
  const body =
    preview.kind === "server" ? { code, serverId: preview.serverId, subjectId: preview.subjectId } : { code };
  const res = await apiFetch("/api/players/me/link-device", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  if (!res.ok) {
    const message = await res.text();
    throw new Error(message || `POST link-device failed: ${res.status}`);
  }
}

/** A game server that may use this player's vault. */
export interface ServerLink {
  serverId: string;
  serverName: string;
  gameId: string;
  subjectId: string;
  subjectName: string;
  createdAt: string;
  lastUsedAt?: string;
}

export async function getServerLinks(): Promise<ServerLink[]> {
  const res = await apiFetch("/api/players/me/links");
  if (!res.ok) throw new Error(`GET links failed: ${res.status}`);
  return res.json();
}

export async function removeServerLink(serverId: string): Promise<void> {
  const res = await apiFetch(`/api/players/me/links/${encodeURIComponent(serverId)}`, { method: "DELETE" });
  if (!res.ok) {
    const message = await res.text();
    throw new Error(message || `DELETE link failed: ${res.status}`);
  }
}

/** Unlinks every game and game server this player has linked, and returns how many there were. */
export async function unlinkAllGames(): Promise<number> {
  const res = await apiFetch("/api/players/me/adapter-tokens/revoke", {
    method: "POST",
  });
  if (!res.ok) {
    const message = await res.text();
    throw new Error(message || `POST revoke failed: ${res.status}`);
  }
  const body: { revoked: number } = await res.json();
  return body.revoked;
}

export interface EligibilityResult {
  itemId: string;
  eligible: boolean;
  reason?: string;
}

export async function getEligibility(gameId: string): Promise<EligibilityResult[]> {
  const res = await apiFetch(`/api/games/${gameId}/eligibility`, { method: "POST" });
  if (!res.ok) throw new Error(`POST eligibility failed: ${res.status}`);
  return res.json();
}

export async function createSession(gameId: string, itemIds: string[]): Promise<{ id: string }> {
  const res = await apiFetch("/api/sessions", {
    method: "POST",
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
  const res = await apiFetch(`/api/shop/${gameId}`);
  if (!res.ok) throw new Error(`GET shop failed: ${res.status}`);
  return res.json();
}

async function shopTransact(
  path: string,
  subcategory: string,
  quantity: number,
): Promise<{ balance: number }> {
  const res = await apiFetch(path, {
    method: "POST",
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

// The ways this account signs in.

export interface Passkey {
  id: string;
  name: string;
  domain: string;
  createdAt: string;
  lastUsedAt: string | null;
}

export interface SignInMethods {
  discord: boolean;
  passkeys: Passkey[];
  recoveryCodesLeft: number;
  /** Whether this session is new enough to add a way in or make new codes. */
  recentSignIn: boolean;
}

async function accountCall(path: string, method: string, body?: unknown): Promise<Response> {
  const res = await apiFetch(path, {
    method,
    ...(body === undefined ? {} : { headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) }),
  });
  if (!res.ok) throw new Error((await res.text()).trim() || `${method} ${path} failed: ${res.status}`);
  return res;
}

export async function getSignInMethods(): Promise<SignInMethods> {
  return (await accountCall("/api/players/me/sign-in", "GET")).json();
}

/** Returns recovery codes with an account's first passkey, and none after. */
export async function addPasskey(name: string): Promise<string[]> {
  const options = await (await accountCall("/api/players/me/passkeys/start", "POST")).json();
  const passkey = await makePasskey(options);
  return (await (await accountCall("/api/players/me/passkeys", "POST", { ...passkey, name })).json()).recoveryCodes;
}

export async function removePasskey(id: string): Promise<void> {
  await accountCall(`/api/players/me/passkeys/${encodeURIComponent(id)}`, "DELETE");
}

export async function newRecoveryCodes(): Promise<string[]> {
  return (await (await accountCall("/api/players/me/recovery-codes", "POST")).json()).recoveryCodes;
}

export async function unlinkDiscord(): Promise<void> {
  await accountCall("/api/players/me/discord", "DELETE");
}

/** Discord's page that adds it to this account. */
export async function startDiscordLink(): Promise<string> {
  return (await (await accountCall("/auth/discord/link", "POST")).json()).url;
}
