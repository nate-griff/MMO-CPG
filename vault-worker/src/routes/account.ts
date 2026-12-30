// The player's own record, wallet and vault capacity.
import { vouchedByVault } from "../auth";
import type { Db } from "../db";
import { nextBandCost, safeAdd, type EconomyConfig } from "../economy";
import { HttpError, json } from "../http";
import type { PlayerRow } from "../model";
import type { Ctx, Route } from "../router";

export function balance(db: Db, playerId: string): number {
  const wallet = db.first<{ balance: number }>("SELECT balance FROM wallets WHERE player_id = ?", playerId);
  if (!wallet) throw new HttpError(500, "failed to load wallet");
  return wallet.balance;
}

/** What a shop trade was for. */
export interface Trade {
  gameId: string;
  subcategory: string;
  quantity: number;
}

/** Adds `amount` coins (negative to take them), records it, and returns the new balance. */
export function changeBalance(
  db: Db,
  playerId: string,
  amount: number,
  reason: string,
  vouchedBy: string,
  trade?: Trade,
): number {
  const wallet = db.first<{ balance: number }>("SELECT balance FROM wallets WHERE player_id = ?", playerId);
  const after = wallet && safeAdd(wallet.balance, amount);
  if (after === undefined || after < 0) throw new HttpError(500, `failed to ${amount < 0 ? "debit" : "credit"} wallet`);
  db.run("UPDATE wallets SET balance = ?, updated_at = CURRENT_TIMESTAMP WHERE player_id = ?", after, playerId);
  db.run(
    `INSERT INTO wallet_transactions (id, player_id, amount, balance_after, reason, vouched_by, game_id, subcategory, quantity)
     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`,
    crypto.randomUUID(),
    playerId,
    amount,
    after,
    reason,
    vouchedBy,
    trade?.gameId ?? null,
    trade?.subcategory ?? null,
    trade?.quantity ?? null,
  );
  return after;
}

export function slots(db: Db, playerId: string): number | undefined {
  return db.first<{ slots: number }>("SELECT slots FROM vault_capacities WHERE player_id = ?", playerId)?.slots;
}

/** A checked-out item keeps its slot, so that it has one to come back to. */
export function usedSlots(db: Db, playerId: string): number {
  return db.first<{ n: number }>(
    "SELECT COUNT(*) AS n FROM canonical_items WHERE owner_id = ? AND vault_state IN ('Stored', 'CheckedOut')",
    playerId,
  )!.n;
}

function capacity(db: Db, playerId: string): { config: EconomyConfig; current: number; cost: number; atMax: boolean } {
  const config = db.first<EconomyConfig>("SELECT * FROM economy_config WHERE id = 1");
  if (!config) throw new HttpError(500, "failed to load economy config");
  const current = slots(db, playerId);
  if (current === undefined) throw new HttpError(500, "failed to load vault capacity");
  return { config, current, ...nextBandCost(config, current) };
}

function me({ db, caller }: Ctx): Response {
  const player = db.first<PlayerRow>("SELECT * FROM players WHERE id = ?", caller!.playerId);
  if (!player) throw new HttpError(500, "player not found");
  return json({ id: player.id, username: player.username, avatarUrl: player.avatar_url || undefined });
}

function vaultCapacity({ db, caller }: Ctx): Response {
  const { config, current, cost, atMax } = capacity(db, caller!.playerId);
  return json({
    slots: current,
    used: usedSlots(db, caller!.playerId),
    nextBandCost: cost,
    atMax,
    slotsPerBand: config.slots_per_band,
  });
}

function purchaseSlots({ db, tx, caller }: Ctx): Response {
  const { playerId } = caller!;
  return tx(() => {
    const { config, current, cost, atMax } = capacity(db, playerId);
    if (atMax) throw new HttpError(400, "vault capacity already at maximum");
    if (balance(db, playerId) < cost) throw new HttpError(400, "insufficient balance");
    const after = changeBalance(db, playerId, -cost, "slot_purchase", vouchedByVault);
    const bought = safeAdd(current, config.slots_per_band);
    if (bought === undefined) throw new HttpError(500, "failed to increase vault capacity");
    db.run("UPDATE vault_capacities SET slots = ?, updated_at = CURRENT_TIMESTAMP WHERE player_id = ?", bought, playerId);
    return json({ slots: bought, used: usedSlots(db, playerId), balance: after });
  });
}

export const routes: Route[] = [
  { method: "GET", surface: "player", path: "/api/players/me", access: "player", handler: me },
  {
    method: "GET",
    surface: "player",
    path: "/api/players/me/wallet",
    access: "player",
    handler: ({ db, caller }) => json({ balance: balance(db, caller!.playerId) }),
  },
  { method: "GET", surface: "player", path: "/api/players/me/vault-capacity", access: "player", handler: vaultCapacity },
  {
    method: "POST",
    surface: "player",
    path: "/api/players/me/vault-capacity/purchase",
    access: "signedIn",
    handler: purchaseSlots,
  },
];
