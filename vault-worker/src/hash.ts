// Synchronous, so that it can be used inside a transaction.
import { createHash, randomBytes } from "node:crypto";

export function sha256Hex(value: string): string {
  return createHash("sha256").update(value).digest("hex");
}

export function randomHex(bytes: number): string {
  return randomBytes(bytes).toString("hex");
}

/** A secret for a mod, a game server or a cookie, and the hash that is stored. */
export function newToken(): { raw: string; hash: string } {
  const raw = randomHex(32);
  return { raw, hash: sha256Hex(raw) };
}
