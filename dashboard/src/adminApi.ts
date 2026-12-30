import type { ShopListing } from "./api";

export interface EconomyConfig {
  startingSlots: number;
  slotsPerBand: number;
  bandBaseCost: number;
  bandGrowthPercent: number;
  maxSlots: number;
  sellItemsPerMinute: number;
  sellItemsPerHour: number;
  sellCoinsPerHour: number;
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

// AdminEditConflictError marks a 409 from one of the full-replace PUTs below:
// someone else saved the same list or config after this admin loaded it, and the vault
// changed nothing. Its message is the vault's own, which says to reload. It's a
// separate class so the panels can offer a reload next to that message.
export class AdminEditConflictError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "AdminEditConflictError";
  }
}

// VersionedEconomyConfig is the economy config plus the ETag of the version it
// was read at, null on the same terms as VersionedRows' below.
export interface VersionedEconomyConfig {
  config: EconomyConfig;
  etag: string | null;
}

// VersionedRows is a list as the vault held it when it was read, plus the ETag
// that identifies that version. Passing the ETag back on save is what lets the
// vault notice someone else's edits in between. It's null only if the response
// had no ETag (say, a proxy stripped it), in which case the save goes out
// without If-Match and overwrites whatever is stored.
export interface VersionedRows<T> {
  rows: T[];
  etag: string | null;
}

// adminFetch issues a credentialed same-origin request to the admin router.
// This bundle is only ever served BY that same admin router (see
// dashboard/admin.html + src/admin-main.tsx, and
// vault-worker/src/worker.ts's asset()) -- unlike the original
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

async function getVersionedRows<T>(path: string, name: string): Promise<VersionedRows<T>> {
  const res = checkAdminResponse(await adminFetch(path));
  if (!res.ok) throw new Error(await errorMessage(res, `GET ${name} failed: ${res.status}`));
  return { rows: (await res.json()) as T[], etag: res.headers.get("ETag") };
}

// putVersionedRows replaces the whole list and resolves to the saved version's
// ETag, for the next save.
async function putVersionedRows<T>(path: string, name: string, rows: T[], etag: string | null): Promise<string | null> {
  const headers: Record<string, string> = { "Content-Type": "application/json" };
  if (etag !== null) headers["If-Match"] = etag;
  const res = checkAdminResponse(await adminFetch(path, { method: "PUT", headers, body: JSON.stringify(rows) }));
  if (res.status === 409) {
    throw new AdminEditConflictError(await errorMessage(res, "Someone else changed this list. Reload it and try again."));
  }
  if (!res.ok) throw new Error(await errorMessage(res, `PUT ${name} failed: ${res.status}`));
  return res.headers.get("ETag");
}

export async function getEconomyConfig(): Promise<VersionedEconomyConfig> {
  const res = checkAdminResponse(await adminFetch("/admin/economy-config"));
  if (!res.ok) throw new Error(await errorMessage(res, `GET economy-config failed: ${res.status}`));
  return { config: (await res.json()) as EconomyConfig, etag: res.headers.get("ETag") };
}

export async function putEconomyConfig(config: EconomyConfig, etag: string | null): Promise<VersionedEconomyConfig> {
  const headers: Record<string, string> = { "Content-Type": "application/json" };
  if (etag !== null) headers["If-Match"] = etag;
  const res = checkAdminResponse(
    await adminFetch("/admin/economy-config", { method: "PUT", headers, body: JSON.stringify(config) }),
  );
  if (res.status === 409) {
    throw new AdminEditConflictError(
      await errorMessage(res, "Someone else changed the economy config. Reload it and try again."),
    );
  }
  if (!res.ok) throw new Error(await errorMessage(res, `PUT economy-config failed: ${res.status}`));
  return { config: (await res.json()) as EconomyConfig, etag: res.headers.get("ETag") };
}

export function getAdminShopListings(gameId: string): Promise<VersionedRows<ShopListing>> {
  return getVersionedRows(`/admin/shop/${gameId}`, "admin shop");
}

export function putAdminShopListings(
  gameId: string,
  listings: ShopListing[],
  etag: string | null,
): Promise<string | null> {
  return putVersionedRows(`/admin/shop/${gameId}`, "admin shop", listings, etag);
}

export function getGameItemMappings(gameId: string): Promise<VersionedRows<GameItemMapping>> {
  return getVersionedRows(`/admin/game-item-mappings/${gameId}`, "game-item-mappings");
}

export function putGameItemMappings(
  gameId: string,
  mappings: GameItemMapping[],
  etag: string | null,
): Promise<string | null> {
  return putVersionedRows(`/admin/game-item-mappings/${gameId}`, "game-item-mappings", mappings, etag);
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

export interface GameServer {
  id: string;
  name: string;
  gameId: string;
  createdAt: string;
  lastUsedAt?: string;
  revokedAt?: string;
}

// ServerSecret comes back once, when a server is added or its secret is
// changed. The vault keeps only a hash and cannot show it again.
export interface ServerSecret {
  id: string;
  secret: string;
}

export async function getGameServers(): Promise<GameServer[]> {
  const res = checkAdminResponse(await adminFetch("/admin/servers"));
  if (!res.ok) throw new Error(await errorMessage(res, `GET servers failed: ${res.status}`));
  return res.json();
}

export async function addGameServer(name: string, gameId: string): Promise<ServerSecret> {
  const res = checkAdminResponse(
    await adminFetch("/admin/servers", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ name, gameId }),
    }),
  );
  if (!res.ok) throw new Error(await errorMessage(res, `POST servers failed: ${res.status}`));
  return res.json();
}

export async function rotateGameServer(id: string): Promise<ServerSecret> {
  const res = checkAdminResponse(
    await adminFetch(`/admin/servers/${encodeURIComponent(id)}/rotate`, { method: "POST" }),
  );
  if (!res.ok) throw new Error(await errorMessage(res, `POST rotate server failed: ${res.status}`));
  return res.json();
}

export async function revokeGameServer(id: string): Promise<void> {
  const res = checkAdminResponse(
    await adminFetch(`/admin/servers/${encodeURIComponent(id)}/revoke`, { method: "POST" }),
  );
  if (!res.ok) throw new Error(await errorMessage(res, `POST revoke server failed: ${res.status}`));
}

export interface RefusedMod {
  id: string;
  name: string;
  reason: string;
  blocked: boolean;
}

export async function getRefusedMods(gameId: string): Promise<RefusedMod[]> {
  const res = checkAdminResponse(await adminFetch(`/admin/mods/${gameId}`));
  if (!res.ok) throw new Error(await errorMessage(res, `GET mods failed: ${res.status}`));
  return res.json();
}

export async function setModBlocked(gameId: string, modId: string, blocked: boolean): Promise<void> {
  const res = checkAdminResponse(
    await adminFetch(`/admin/mods/${gameId}/${encodeURIComponent(modId)}/${blocked ? "block" : "unblock"}`, {
      method: "POST",
    }),
  );
  if (!res.ok) throw new Error(await errorMessage(res, `POST mod failed: ${res.status}`));
}

// PlayerLink is one game linked to a player's vault. The subject fields are
// whatever the game sent when it linked. The vault does not check them.
export interface PlayerLink {
  kind: "server" | "mod";
  gameId: string;
  serverName: string | null;
  subjectId: string | null;
  subjectName: string | null;
  createdAt: string;
  lastUsedAt: string | null;
}

// An entry with no accountId is a Discord ID that has not signed in yet, and
// username and avatarUrl may be empty for it. An account that signs in with
// passkeys only has no discordId.
export interface AllowedPlayer {
  accountId: string | null;
  discordId: string | null;
  username: string | null;
  avatarUrl: string | null;
  admin: boolean;
  passkeys: number;
  suspended: boolean;
  addedAt: string;
  links: PlayerLink[];
}

export interface AccessRequest {
  accountId: string | null;
  discordId: string | null;
  username: string | null;
  avatarUrl: string | null;
  requestedAt: string;
  lastAttemptAt: string;
}

export interface PlayerList {
  players: AllowedPlayer[];
  requests: AccessRequest[];
}

// getPlayers resolves to null when this vault has no player list. The Go vault
// serves the admin page itself, with a 200, for any path it has no route for,
// so an HTML answer means the same as a 404.
export async function getPlayers(): Promise<PlayerList | null> {
  const res = checkAdminResponse(await adminFetch("/admin/players"));
  if (res.status === 404) return null;
  if (!res.ok) throw new Error(await errorMessage(res, `GET players failed: ${res.status}`));
  if (res.headers.get("Content-Type")?.startsWith("text/html")) return null;
  return res.json();
}

// addPlayer approves a waiting account, or a Discord ID that has not asked yet.
export async function addPlayer(who: { accountId: string } | { discordId: string }): Promise<void> {
  const res = checkAdminResponse(
    await adminFetch("/admin/players", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(who),
    }),
  );
  if (!res.ok) throw new Error(await errorMessage(res, `POST players failed: ${res.status}`));
}

// id is an account ID, or the Discord ID of someone without an account.
export async function removePlayer(id: string): Promise<void> {
  const res = checkAdminResponse(await adminFetch(`/admin/players/${encodeURIComponent(id)}`, { method: "DELETE" }));
  if (!res.ok) throw new Error(await errorMessage(res, `DELETE player failed: ${res.status}`));
}

export async function dismissAccessRequest(id: string): Promise<void> {
  const res = checkAdminResponse(
    await adminFetch(`/admin/access-requests/${encodeURIComponent(id)}`, { method: "DELETE" }),
  );
  if (!res.ok) throw new Error(await errorMessage(res, `DELETE access request failed: ${res.status}`));
}

// One change an administrator made, as the vault recorded it.
export interface LogEntry {
  id: number;
  at: string;
  /** Null only for a change by someone with no account left to name. */
  adminAccountId: string | null;
  adminDiscordId: string | null;
  adminUsername: string | null;
  action: string;
  detail: string;
}

/** The latest changes, newest first. */
export async function getAdminLog(): Promise<LogEntry[]> {
  const res = checkAdminResponse(await adminFetch("/admin/log"));
  if (!res.ok) throw new Error(await errorMessage(res, `GET log failed: ${res.status}`));
  return res.json();
}

/** What a vault, or a backup of one, holds. */
export interface VaultTotals {
  players: number;
  items: number;
  units: number;
  coins: number;
}

export async function getBackupStatus(): Promise<{ totals: VaultTotals; empty: boolean }> {
  const res = checkAdminResponse(await adminFetch("/admin/backup/status"));
  if (!res.ok) throw new Error(await errorMessage(res, `GET backup status failed: ${res.status}`));
  return res.json();
}

/** The whole vault as a file, under the name the vault gives it. */
export async function getBackup(): Promise<{ name: string; file: Blob }> {
  const res = checkAdminResponse(await adminFetch("/admin/backup"));
  if (!res.ok) throw new Error(await errorMessage(res, `GET backup failed: ${res.status}`));
  const name = /filename="([^"]+)"/.exec(res.headers.get("Content-Disposition") ?? "")?.[1];
  return { name: name ?? "vault-backup.json", file: await res.blob() };
}

export async function restoreBackup(file: string, replace: boolean): Promise<VaultTotals> {
  const answer = await adminFetch(`/admin/restore${replace ? "?replace=yes" : ""}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: file,
  });
  // An administrator gets this 403 too, when their sign-in is too old to restore.
  if (answer.status === 403 && (await answer.clone().text()).startsWith("sign in again")) {
    throw new Error("Your last sign-in was more than ten minutes ago. Log out, sign in again, then restore.");
  }
  const res = checkAdminResponse(answer);
  if (!res.ok) throw new Error(await errorMessage(res, `Restore failed: ${res.status}`));
  return ((await res.json()) as { totals: VaultTotals }).totals;
}

/** A craft or trade in the game that pays more coins than its ingredients cost. */
export interface CoinLoop {
  how: string;
  from: Record<string, number>;
  to: Record<string, number>;
  cost: number;
  paid: number;
}

export async function getCoinLoops(gameId: string): Promise<CoinLoop[]> {
  const res = checkAdminResponse(await adminFetch(`/admin/shop/${gameId}/loops`));
  if (!res.ok) throw new Error(await errorMessage(res, `GET loops failed: ${res.status}`));
  return ((await res.json()) as { loops: CoinLoop[] }).loops;
}

export interface AccountHistory {
  id: string;
  username: string;
  joinedAt: string;
  suspension: { reason: string; at: string } | null;
  balance: number;
  items: {
    id: string;
    category: string;
    subcategory: string;
    material?: string;
    tier: number;
    quantity: number;
    originGame: string;
    state: string;
  }[];
  transactions: {
    at: string;
    amount: number;
    balanceAfter: number;
    reason: string;
    gameId: string | null;
    subcategory: string | null;
    quantity: number | null;
  }[];
  sessions: { id: string; gameId: string; status: string; items: number; startedAt: string; endedAt: string | null }[];
}

export async function getAccount(id: string): Promise<AccountHistory> {
  const res = checkAdminResponse(await adminFetch(`/admin/accounts/${encodeURIComponent(id)}`));
  if (!res.ok) throw new Error(await errorMessage(res, `GET account failed: ${res.status}`));
  return res.json();
}

export async function suspendAccount(id: string, reason: string): Promise<void> {
  const res = checkAdminResponse(
    await adminFetch(`/admin/accounts/${encodeURIComponent(id)}/suspend`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ reason }),
    }),
  );
  if (!res.ok) throw new Error(await errorMessage(res, `Suspend failed: ${res.status}`));
}

export async function liftSuspension(id: string): Promise<void> {
  const res = checkAdminResponse(
    await adminFetch(`/admin/accounts/${encodeURIComponent(id)}/lift`, { method: "POST" }),
  );
  if (!res.ok) throw new Error(await errorMessage(res, `Lift failed: ${res.status}`));
}
