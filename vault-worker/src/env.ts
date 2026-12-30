import type { VaultDO } from "./vault";

export interface Env {
  VAULT: DurableObjectNamespace<VaultDO>;
  ASSETS: Fetcher;
  BASE_URL: string;
  ADMIN_BASE_URL: string;
  DISCORD_CLIENT_ID: string;
  DISCORD_CLIENT_SECRET: string;
  /** Comma-separated Discord IDs of administrators. */
  ADMIN_DISCORD_IDS?: string;
  /** Comma-separated account IDs of administrators, for those without Discord. */
  ADMIN_PLAYER_IDS?: string;
  /** The domain passkeys are made for. Empty means the player site's host name. */
  WEBAUTHN_RP_ID?: string;
  VERSION?: string;
}

export type Surface = "player" | "admin";

const listed = (value: string | undefined) => new Set((value ?? "").split(",").map((v) => v.trim()).filter(Boolean));

export const adminIds = (env: Env) => listed(env.ADMIN_DISCORD_IDS);
export const adminAccountIds = (env: Env) => listed(env.ADMIN_PLAYER_IDS);

/** With neither setting naming anyone, nobody is an administrator. */
export function isAdmin(env: Env, player: { id: string; discord_id: string | null }): boolean {
  return (player.discord_id !== null && adminIds(env).has(player.discord_id)) || adminAccountIds(env).has(player.id);
}

export const baseUrl = (env: Env, surface: Surface) => (surface === "admin" ? env.ADMIN_BASE_URL : env.BASE_URL);

/** Passkeys are tied to this. Changing it leaves the ones already made unusable on their own. */
export const rpId = (env: Env) => env.WEBAUTHN_RP_ID || new URL(env.BASE_URL).hostname;

/** The names of required settings that are missing. */
export function missingSettings(env: Env): string[] {
  return (["BASE_URL", "ADMIN_BASE_URL", "DISCORD_CLIENT_ID", "DISCORD_CLIENT_SECRET"] as const).filter((k) => !env[k]);
}
