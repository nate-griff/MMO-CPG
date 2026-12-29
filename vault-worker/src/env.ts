import type { VaultDO } from "./vault";

export interface Env {
  VAULT: DurableObjectNamespace<VaultDO>;
  ASSETS: Fetcher;
  BASE_URL: string;
  ADMIN_BASE_URL: string;
  DISCORD_CLIENT_ID: string;
  DISCORD_CLIENT_SECRET: string;
  /** Comma-separated Discord IDs. Empty means nobody is an administrator. */
  ADMIN_DISCORD_IDS?: string;
  VERSION?: string;
}

export type Surface = "player" | "admin";

export function adminIds(env: Env): Set<string> {
  return new Set((env.ADMIN_DISCORD_IDS ?? "").split(",").map((v) => v.trim()).filter(Boolean));
}

/** The names of required settings that are missing. */
export function missingSettings(env: Env): string[] {
  return (["BASE_URL", "ADMIN_BASE_URL", "DISCORD_CLIENT_ID", "DISCORD_CLIENT_SECRET"] as const).filter((k) => !env[k]);
}
