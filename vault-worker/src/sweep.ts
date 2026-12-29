// The abandoned-checkout sweeper (Go's internal/reconcile). The object's one
// alarm runs it, and it is set only while something is checked out, so that an
// idle object sleeps.
import type { Db } from "./db";

export const sweepIntervalMs = 60_000;

/** Whether the alarm has anything left to do. */
export function hasSweepWork(_db: Db): boolean {
  return false;
}

/** Called when the alarm is set after having been off. */
export function onArm(_db: Db, _now: number): void {}

/** One pass. Returns how many sessions were abandoned. */
export function sweep(_db: Db, _tx: <T>(work: () => T) => T, _now: number): number {
  return 0;
}
