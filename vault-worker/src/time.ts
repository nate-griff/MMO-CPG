/** The text form CURRENT_TIMESTAMP writes (UTC), so that comparing text compares times. */
export function sqlTime(ms: number = Date.now()): string {
  return new Date(ms).toISOString().slice(0, 19).replace("T", " ");
}

/** A stored time as Go puts it in JSON, such as 2026-12-29T18:00:00Z. */
export function rfc3339(stored: string): string {
  return stored.replace(" ", "T") + (stored.endsWith("Z") ? "" : "Z");
}
