// Looking at one player's vault and history, and suspending them.
import { logAdmin } from "../adminlog";
import type { Db } from "../db";
import { adminIds } from "../env";
import { empty, field, HttpError, isString, json, readObject } from "../http";
import type { ItemRow, PlayerRow } from "../model";
import type { Ctx, Route } from "../router";
import { rfc3339 } from "../time";

const admin = { surface: "admin", access: "admin" } as const;

const maxReasonLength = 200;
const historyLength = 100;
const sessionCount = 20;

function findPlayer(db: Db, id: string): PlayerRow {
  const player = db.first<PlayerRow>("SELECT * FROM players WHERE id = ?", id);
  if (!player) throw new HttpError(404, "no such player");
  return player;
}

interface TransactionRow {
  amount: number;
  balance_after: number;
  reason: string;
  game_id: string | null;
  subcategory: string | null;
  quantity: number | null;
  created_at: string;
}

interface SessionRow {
  id: string;
  game_id: string;
  status: string;
  item_ids_json: string;
  started_at: string;
  ended_at: string | null;
}

function show({ db, params }: Ctx): Response {
  const player = findPlayer(db, params.id!);
  const suspension = db.first<{ reason: string; created_at: string }>(
    "SELECT reason, created_at FROM suspensions WHERE player_id = ?",
    player.id,
  );
  const balance = db.first<{ balance: number }>("SELECT balance FROM wallets WHERE player_id = ?", player.id)?.balance ?? 0;
  const items = db
    .all<ItemRow>("SELECT * FROM canonical_items WHERE owner_id = ? AND vault_state != 'Consumed' ORDER BY created_at, id", player.id)
    .map((row) => ({
      id: row.id,
      category: row.category,
      subcategory: row.subcategory,
      material: row.material || undefined,
      tier: row.tier,
      quantity: row.quantity,
      originGame: row.origin_game,
      state: row.vault_state,
    }));
  // Newest first. The row id settles trades made within the same second.
  const transactions = db
    .all<TransactionRow>(
      "SELECT * FROM wallet_transactions WHERE player_id = ? ORDER BY created_at DESC, rowid DESC LIMIT ?",
      player.id,
      historyLength,
    )
    .map((row) => ({
      at: rfc3339(row.created_at),
      amount: row.amount,
      balanceAfter: row.balance_after,
      reason: row.reason,
      gameId: row.game_id,
      subcategory: row.subcategory,
      quantity: row.quantity,
    }));
  const sessions = db
    .all<SessionRow>(
      "SELECT * FROM checkout_sessions WHERE player_id = ? ORDER BY started_at DESC, rowid DESC LIMIT ?",
      player.id,
      sessionCount,
    )
    .map((row) => ({
      id: row.id,
      gameId: row.game_id,
      status: row.status,
      items: ((JSON.parse(row.item_ids_json) as string[] | null) ?? []).length,
      startedAt: rfc3339(row.started_at),
      endedAt: row.ended_at === null ? null : rfc3339(row.ended_at),
    }));
  return json({
    id: player.id,
    username: player.username,
    joinedAt: rfc3339(player.created_at),
    suspension: suspension ? { reason: suspension.reason, at: rfc3339(suspension.created_at) } : null,
    balance,
    items,
    transactions,
    sessions,
  });
}

const named = (player: PlayerRow) => `${player.username}, player ${player.id}`;

/**
 * Stops a player using the vault, on the dashboard and in their games, and keeps
 * everything they have. A game they have items out in can still hand them back.
 */
async function suspend(ctx: Ctx): Promise<Response> {
  const reason = (field(await readObject(ctx.request), "reason", isString) ?? "").trim();
  if ([...reason].length > maxReasonLength) throw new HttpError(400, `a reason is at most ${maxReasonLength} characters`);
  ctx.tx(() => {
    const player = findPlayer(ctx.db, ctx.params.id!);
    if (adminIds(ctx.env).has(player.discord_id)) throw new HttpError(400, "an administrator cannot be suspended");
    ctx.db.run(
      "INSERT INTO suspensions (player_id, reason) VALUES (?, ?) ON CONFLICT (player_id) DO UPDATE SET reason = excluded.reason",
      player.id,
      reason,
    );
    ctx.db.run("DELETE FROM web_sessions WHERE player_id = ?", player.id);
    logAdmin(ctx, "Suspended a player", reason ? `${named(player)}: ${reason}` : named(player));
  });
  console.log(`admin suspended player ${ctx.params.id}`);
  return empty();
}

function lift(ctx: Ctx): Response {
  ctx.tx(() => {
    const player = findPlayer(ctx.db, ctx.params.id!);
    if (ctx.db.change("DELETE FROM suspensions WHERE player_id = ?", player.id) === 0) {
      throw new HttpError(404, "that player is not suspended");
    }
    logAdmin(ctx, "Lifted a suspension", named(player));
  });
  console.log(`admin lifted the suspension of player ${ctx.params.id}`);
  return empty();
}

export const routes: Route[] = [
  { ...admin, method: "GET", path: "/admin/accounts/:id", handler: show },
  { ...admin, method: "POST", path: "/admin/accounts/:id/suspend", handler: suspend },
  { ...admin, method: "POST", path: "/admin/accounts/:id/lift", handler: lift },
];
