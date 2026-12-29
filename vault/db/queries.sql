-- name: CreatePlayer :one
INSERT INTO players (id, discord_id, username, avatar_url)
VALUES (?, ?, ?, ?)
RETURNING *;

-- name: GetPlayerByDiscordID :one
SELECT * FROM players WHERE discord_id = ?;

-- name: GetPlayerByID :one
SELECT * FROM players WHERE id = ?;

-- name: UpdatePlayerProfile :one
UPDATE players
SET username = sqlc.arg(username), avatar_url = sqlc.arg(avatar_url)
WHERE id = sqlc.arg(id)
RETURNING *;

-- name: ListItemsByOwner :many
-- Excludes Consumed: a claimed-and-given item is permanently gone from the
-- vault (see Reconcile), and "my items" should reflect what the player
-- currently has in the vault, not its full history. Locked items still
-- surface here on purpose, since they are inaccessible, not gone, and
-- hiding them would make a stuck item invisible instead of just unusable.
SELECT * FROM canonical_items WHERE owner_id = ? AND vault_state != 'Consumed' ORDER BY created_at;

-- name: CountStoredItemsByOwner :one
SELECT COUNT(*) FROM canonical_items WHERE owner_id = ? AND vault_state IN ('Stored', 'CheckedOut');

-- name: CreateWallet :one
INSERT INTO wallets (player_id) VALUES (?) RETURNING *;

-- name: GetWalletByPlayerID :one
SELECT * FROM wallets WHERE player_id = ?;

-- name: DebitWallet :one
UPDATE wallets
SET balance = balance - sqlc.arg(amount), updated_at = CURRENT_TIMESTAMP
WHERE player_id = sqlc.arg(player_id)
RETURNING *;

-- name: CreateWalletTransaction :one
INSERT INTO wallet_transactions (id, player_id, amount, balance_after, reason, vouched_by)
VALUES (?, ?, ?, ?, ?, ?)
RETURNING *;

-- name: CreateVaultCapacity :one
INSERT INTO vault_capacities (player_id, slots) VALUES (?, ?) RETURNING *;

-- name: GetVaultCapacityByPlayerID :one
SELECT * FROM vault_capacities WHERE player_id = ?;

-- name: IncrementVaultCapacitySlots :one
UPDATE vault_capacities
SET slots = slots + sqlc.arg(delta), updated_at = CURRENT_TIMESTAMP
WHERE player_id = sqlc.arg(player_id)
RETURNING *;

-- name: GetEconomyConfig :one
SELECT * FROM economy_config WHERE id = 1;

-- name: UpdateEconomyConfig :one
UPDATE economy_config
SET starting_slots = sqlc.arg(starting_slots),
    slots_per_band = sqlc.arg(slots_per_band),
    band_base_cost = sqlc.arg(band_base_cost),
    band_growth_percent = sqlc.arg(band_growth_percent),
    max_slots = sqlc.arg(max_slots),
    updated_at = CURRENT_TIMESTAMP
WHERE id = 1
RETURNING *;

-- name: CreateAdapterToken :one
INSERT INTO adapter_tokens (token_hash, player_id, label, game_id) VALUES (?, ?, ?, ?) RETURNING *;

-- A token stops working when it is revoked, or after 90 days without a
-- request. Every accepted request touches last_used_at, so a game that is
-- still being played never has to link again.
-- name: GetAdapterTokenByHash :one
SELECT * FROM adapter_tokens
WHERE token_hash = ? AND revoked_at IS NULL
  AND COALESCE(last_used_at, created_at) > datetime('now', '-90 days');

-- name: RevokeAdapterTokensForPlayer :execrows
UPDATE adapter_tokens SET revoked_at = CURRENT_TIMESTAMP
WHERE player_id = ? AND revoked_at IS NULL;

-- A confirmed code that no game has collected yet would still turn into a
-- token, so revoking has to close those too.
-- name: ExpireDeviceLinksForPlayer :exec
UPDATE device_links SET status = 'Expired'
WHERE player_id = ? AND status = 'Confirmed';

-- name: TouchAdapterToken :exec
UPDATE adapter_tokens SET last_used_at = CURRENT_TIMESTAMP WHERE token_hash = ?;

-- name: CreateDeviceLink :one
INSERT INTO device_links (code, expires_at, game_id) VALUES (?, ?, ?) RETURNING *;

-- name: GetDeviceLinkByCode :one
SELECT * FROM device_links WHERE code = ?;

-- name: ConfirmDeviceLink :one
UPDATE device_links SET player_id = sqlc.arg(player_id), status = 'Confirmed'
WHERE code = sqlc.arg(code) AND status = 'Pending' AND expires_at > CURRENT_TIMESTAMP
RETURNING *;

-- name: ClaimDeviceLink :one
UPDATE device_links SET status = 'Claimed'
WHERE code = sqlc.arg(code) AND status = 'Confirmed'
RETURNING *;

-- ExpireStaleDeviceLinks is the device-link reaper's one write (issue #72
-- item 3b): no other code path ever writes status = 'Expired' (Poll only
-- ever *reads* expires_at to decide what to answer with -- see
-- adapterlink.go's Poll handler), so an unconfirmed or confirmed-but-never-
-- claimed code past its expires_at would otherwise sit in the table forever.
--
-- now is passed in from Go (time.Now().UTC()) rather than compared against
-- SQLite's own CURRENT_TIMESTAMP, mirroring ListStaleActiveSessions'
-- sqlc.arg(cutoff) pattern above and Poll's own time.Now().UTC().After(...)
-- checks: everything that reasons about device_links.expires_at in this
-- codebase compares it against a Go-side UTC timestamp for the same reason
-- (SQLite stores these as text and CURRENT_TIMESTAMP is always UTC, so a
-- consistent UTC source on the Go side is what keeps every comparison --
-- Confirm's, Poll's, and this reaper's -- agreeing on what "expired" means).
--
-- No compare-and-swap read-then-write dance is needed here the way
-- MarkCheckoutSessionAbandoned needs one: this single UPDATE's WHERE clause
-- already re-evaluates each row's real, current status and expires_at at
-- the instant it runs, so a concurrent Confirm or Poll that changes a row's
-- status out from under this statement (Confirmed -> Claimed, say) simply
-- stops matching the WHERE clause for that row -- there is no separate
-- "candidate list read earlier" to go stale, because there is no separate
-- read step at all.
-- name: ExpireStaleDeviceLinks :execrows
UPDATE device_links SET status = 'Expired'
WHERE status IN ('Pending', 'Confirmed') AND expires_at < sqlc.arg(now);

-- name: ListGameItemMappings :many
SELECT * FROM game_item_mappings WHERE game_id = ? ORDER BY native_item_id;

-- name: GetGameItemMappingByNativeID :one
SELECT * FROM game_item_mappings WHERE game_id = ? AND native_item_id = ?;

-- name: GetGameItemMappingByReverseKey :one
SELECT * FROM game_item_mappings
WHERE game_id = ? AND category = ? AND subcategory = ? AND COALESCE(material, '') = COALESCE(?, '');

-- name: DeleteGameItemMappings :exec
DELETE FROM game_item_mappings WHERE game_id = ?;

-- name: CreateGameItemMapping :one
INSERT INTO game_item_mappings (id, game_id, native_item_id, category, subcategory, base_tier, material, element, max_durability)
VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING *;

-- name: CreateCanonicalItem :one
INSERT INTO canonical_items
    (id, owner_id, category, subcategory, tier, material, stats_json, quantity, origin_game, origin_item_id, tags_json, vouched_by)
VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
RETURNING *;

-- name: ListShopListings :many
SELECT * FROM shop_listings WHERE game_id = ? ORDER BY subcategory;

-- name: ListOtherGamesShopListings :many
SELECT * FROM shop_listings WHERE game_id != ? ORDER BY subcategory, game_id;
-- name: GetShopListingBySubcategory :one
SELECT * FROM shop_listings WHERE game_id = ? AND subcategory = ?;

-- name: DeleteShopListings :exec
DELETE FROM shop_listings WHERE game_id = ?;

-- name: CreateShopListing :one
INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price)
VALUES (?, ?, ?, ?, ?, ?) RETURNING *;

-- name: ListImportRulesByGameID :many
SELECT * FROM import_rules WHERE game_id = ?;

-- name: ListItemsByOwnerAndVaultState :many
SELECT * FROM canonical_items WHERE owner_id = ? AND vault_state = ? ORDER BY created_at;

-- name: GetCanonicalItemByID :one
SELECT * FROM canonical_items WHERE id = ?;

-- name: CreateCheckoutSession :one
INSERT INTO checkout_sessions (id, player_id, game_id, item_ids_json) VALUES (?, ?, ?, ?) RETURNING *;

-- name: GetCheckoutSessionByID :one
SELECT * FROM checkout_sessions WHERE id = ?;

-- name: GetActiveCheckoutSessionByPlayerAndGame :one
SELECT * FROM checkout_sessions WHERE player_id = ? AND game_id = ? AND status = 'Active' ORDER BY started_at DESC LIMIT 1;

-- The `AND vault_state = 'Stored'` predicate makes this a compare-and-swap
-- rather than a blind write: combined with RETURNING + :one, a row that is no
-- longer Stored yields sql.ErrNoRows instead of silently re-checking-out an
-- item that some other path already moved. The checkout handler re-reads and
-- validates each row inside the same transaction first, so this is defence in
-- depth against ever double-issuing one vault item into a game.
-- name: UpdateCanonicalItemCheckedOut :one
UPDATE canonical_items
SET vault_state = 'CheckedOut', checked_out_to_game_id = sqlc.arg(game_id), checked_out_to_session_id = sqlc.arg(session_id)
WHERE id = sqlc.arg(id) AND vault_state = 'Stored'
RETURNING *;

-- NOTE (applies to this whole file): keep comments ASCII-only. A non-ASCII
-- byte in a comment attached to a query shifts the byte offsets sqlc uses to
-- rewrite sqlc.arg(), silently corrupting the generated SQL (an em dash here
-- produced `SET stats_json ?1`, dropping the `=`).

-- UpdateCanonicalItemLiveState writes an in-game item's reported live state
-- back onto its vault row mid-session. Like UpdateCanonicalItemCheckedOut it
-- is a compare-and-swap, here on `vault_state = 'CheckedOut'`: the handler has
-- already proved the item id belongs to the caller's active session, and this
-- makes the write itself structurally unable to touch a row that is not live
-- in a game, yielding sql.ErrNoRows instead of silently overwriting a Stored,
-- Consumed or Locked item.
-- name: UpdateCanonicalItemLiveState :one
UPDATE canonical_items
SET stats_json = sqlc.arg(stats_json), quantity = sqlc.arg(quantity)
WHERE id = sqlc.arg(id) AND vault_state = 'CheckedOut'
RETURNING *;

-- UpdateCanonicalItemReconciled returns an item to the vault at the end of a
-- session (vault_state 'Stored', or 'Consumed' when the game reported it used
-- up) and clears the checked-out pointers. Same CheckedOut compare-and-swap as
-- above, so a row that some other path already moved cannot be quietly freed.
-- name: UpdateCanonicalItemReconciled :one
UPDATE canonical_items
SET vault_state = sqlc.arg(vault_state), checked_out_to_game_id = NULL, checked_out_to_session_id = NULL
WHERE id = sqlc.arg(id) AND vault_state = 'CheckedOut'
RETURNING *;

-- name: UpdateCheckoutSessionHeartbeat :exec
UPDATE checkout_sessions SET last_heartbeat_at = CURRENT_TIMESTAMP WHERE id = ?;

-- ClaimCheckoutSession makes one game client the exclusive holder of an
-- Active session, and starts its heartbeat clock in the same write. It is a
-- compare-and-swap on claim_id: sql.ErrNoRows means the session is missing,
-- not this player's, not Active, or already claimed with a different id.
-- Repeating a claim with the same id matches again, so a client whose first
-- response was lost can safely retry. Stamping last_heartbeat_at here matters:
-- it moves the session onto the abandon sweep's Locked branch, so a client
-- that dies right after claiming cannot have its items returned to Stored.
-- name: ClaimCheckoutSession :one
UPDATE checkout_sessions
SET claim_id = sqlc.arg(claim_id), last_heartbeat_at = CURRENT_TIMESTAMP
WHERE id = sqlc.arg(id) AND player_id = sqlc.arg(player_id) AND status = 'Active'
  AND (claim_id IS NULL OR claim_id = sqlc.arg(claim_id))
RETURNING *;

-- UpdateCheckoutSessionReconciled closes out a session at the end of
-- Reconcile. Same compare-and-swap pattern as UpdateCanonicalItemCheckedOut /
-- UpdateCanonicalItemReconciled above: WHERE status = 'Active' + RETURNING +
-- :one turns a session some other path already moved (e.g. Task 10's abandon
-- sweep marking it Abandoned) into sql.ErrNoRows instead of silently
-- overwriting it back to Reconciled. Previously a blind :exec write, correct
-- today only because _txlock=immediate serialises it against the sweeper --
-- i.e. resting on a DSN query-string parameter rather than the statement
-- itself; this makes the statement itself the guarantee.
-- name: UpdateCheckoutSessionReconciled :one
UPDATE checkout_sessions SET status = 'Reconciled', ended_at = CURRENT_TIMESTAMP
WHERE id = sqlc.arg(id) AND status = 'Active'
RETURNING *;

-- ReopenLockedSessionItem takes an item the abandon sweep Locked back to
-- CheckedOut, so that Reconcile can apply a late final report to it in the same
-- transaction. An item an administrator already settled is no longer Locked, or
-- no longer points at this session, and yields sql.ErrNoRows.
-- name: ReopenLockedSessionItem :one
UPDATE canonical_items SET vault_state = 'CheckedOut'
WHERE id = sqlc.arg(id) AND vault_state = 'Locked' AND checked_out_to_session_id = sqlc.arg(session_id)
RETURNING *;

-- UpdateCheckoutSessionLateReconciled closes an Abandoned session once its
-- claiming client's late final report has been applied. Only that client's claim
-- matches, and only once: a repeat finds the session Reconciled.
-- name: UpdateCheckoutSessionLateReconciled :one
UPDATE checkout_sessions SET status = 'Reconciled', ended_at = CURRENT_TIMESTAMP
WHERE id = sqlc.arg(id) AND status = 'Abandoned' AND claim_id = sqlc.arg(claim_id)
RETURNING *;

-- ListStaleActiveSessions finds the candidates for Task 10's abandon sweep:
-- sessions still Active whose adapter stopped heartbeating.
--
-- The predicate is split into two independent branches by whether a
-- heartbeat ever arrived at all (issue: rc.2 stabilization B2):
--
--   - A session that DID heartbeat at least once is judged by
--     heartbeat_cutoff (a short window, e.g. 5 minutes): once a live game
--     proved it was there, a few minutes of silence really does mean the
--     game vanished.
--   - A session that has NEVER heartbeated is judged by
--     never_heartbeat_cutoff (a much longer window) against started_at
--     instead. The dashboard - where every checkout session is actually
--     created - never calls the heartbeat endpoint at all (confirmed: no
--     occurrence of "heartbeat" anywhere in dashboard/src/), so a player who
--     checks an item out from the dashboard before launching Minecraft would
--     otherwise get their session judged abandoned by a clock meant for
--     "the game stopped calling in", not "the game hasn't been launched
--     yet". Collapsing both cases onto one short cutoff (the pre-fix
--     behavior) permanently Locked a perfectly normal dashboard checkout's
--     items after 5 minutes, with no admin-unlock tooling in Phase 1 to
--     recover them.
--
-- This is only a candidate list. It is read outside any transaction, so a
-- concurrent heartbeat or reconcile can change any of these rows before the
-- sweep gets round to writing; MarkCheckoutSessionAbandoned below re-evaluates
-- this exact predicate as a compare-and-swap before anything is written.
-- name: ListStaleActiveSessions :many
SELECT * FROM checkout_sessions
WHERE status = 'Active' AND ended_at IS NULL
  AND (
    (last_heartbeat_at IS NOT NULL AND last_heartbeat_at < sqlc.arg(heartbeat_cutoff))
    OR (last_heartbeat_at IS NULL AND started_at < sqlc.arg(never_heartbeat_cutoff))
  );

-- MarkCheckoutSessionAbandoned is the sweep's decision point, and is a
-- compare-and-swap in the same style as UpdateCanonicalItemCheckedOut /
-- UpdateCanonicalItemReconciled: RETURNING + :one turns a row that no longer
-- matches into sql.ErrNoRows instead of a silent blind write.
--
-- The WHERE clause deliberately repeats ListStaleActiveSessions' *whole*
-- staleness predicate (both branches - see that query's comment), not just
-- `status = 'Active'`. Between the candidate read and this write, the mod can
-- legitimately either reconcile the session (status stops being 'Active' -
-- caught by the status/ended_at clauses) or simply send a late heartbeat that
-- proves it is alive (status stays 'Active' - caught only by the heartbeat
-- clause, and also flips last_heartbeat_at from NULL to non-NULL, moving the
-- row from the never-heartbeat branch to the heartbeat branch out from under
-- this re-check). Re-checking staleness here is what makes "this session is
-- dead" a single atomic decision rather than a stale one carried over from
-- the earlier read.
--
-- The caller tells the two branches apart on the row this returns: RETURNING
-- includes last_heartbeat_at, so `session.LastHeartbeatAt.Valid` is exactly
-- which branch matched - NULL means "never heartbeated", the only case where
-- it is safe to return the session's items straight to Stored instead of
-- Locked (see sweepSession).
-- name: MarkCheckoutSessionAbandoned :one
UPDATE checkout_sessions SET status = 'Abandoned'
WHERE id = sqlc.arg(id)
  AND status = 'Active' AND ended_at IS NULL
  AND (
    (last_heartbeat_at IS NOT NULL AND last_heartbeat_at < sqlc.arg(heartbeat_cutoff))
    OR (last_heartbeat_at IS NULL AND started_at < sqlc.arg(never_heartbeat_cutoff))
  )
RETURNING *;

-- MarkCanonicalItemLocked strands an item whose session was abandoned: it was
-- live in a game the vault lost contact with, so its true state is unknown and
-- it must not be spendable from the vault until an admin resolves it (see
-- ResolveLockedItem). Same CheckedOut
-- compare-and-swap as UpdateCanonicalItemReconciled, so the sweep is
-- structurally unable to drag an item that some other path already returned to
-- the vault back out of Stored.
-- name: MarkCanonicalItemLocked :one
UPDATE canonical_items SET vault_state = 'Locked'
WHERE id = sqlc.arg(id) AND vault_state = 'CheckedOut'
RETURNING *;

-- ListLockedItems is the admin view of every item the abandon sweep stranded,
-- oldest first, with who owns it and which session it was checked out to.
-- name: ListLockedItems :many
SELECT ci.id, ci.owner_id, p.username AS owner_username, ci.category, ci.subcategory,
    ci.material, ci.quantity, ci.origin_game, ci.checked_out_to_session_id
FROM canonical_items ci
JOIN players p ON p.id = ci.owner_id
WHERE ci.vault_state = 'Locked'
ORDER BY ci.created_at, ci.id;

-- ResolveLockedItem settles a Locked item, and only the admin listener calls it:
-- whether the player still holds the item in game is something no query can
-- tell. The only other way out of Locked is ReopenLockedSessionItem. Compare-and-swap on Locked, so two admins (or two clicks)
-- cannot both resolve one item. Clears the checked-out pointers either way,
-- as UpdateCanonicalItemReconciled does.
-- name: ResolveLockedItem :one
UPDATE canonical_items
SET vault_state = sqlc.arg(vault_state), checked_out_to_game_id = NULL, checked_out_to_session_id = NULL
WHERE id = sqlc.arg(id) AND vault_state = 'Locked'
RETURNING *;

-- name: GetStoredItemByOwnerAndSubcategory :one
SELECT * FROM canonical_items
WHERE owner_id = ? AND subcategory = ? AND vault_state = 'Stored'
ORDER BY created_at LIMIT 1;

-- ListStoredItemsByOwnerAndSubcategory is GetStoredItemByOwnerAndSubcategory's
-- multi-row counterpart (issue #67): stacking across Stored rows for the same
-- subcategory is conditional (a shop purchase and an import land in separate
-- rows, and imports that differ in any stat/tag are separate rows too), so a
-- player's holdings of a subcategory are routinely split across more than one
-- row. Sell sums every row here rather than trusting a single row to cover
-- the whole request. Same ORDER BY created_at (oldest first) as the :one
-- query above, so callers that debit oldest-first get the same row picked
-- first as the single-row lookup would have picked. Only rows from the game
-- being sold in are listed: a sale never takes another game's items.
-- name: ListStoredItemsByOwnerAndSubcategory :many
SELECT * FROM canonical_items
WHERE owner_id = ? AND subcategory = ? AND origin_game = ? AND vault_state = 'Stored'
ORDER BY created_at;

-- name: GetStoredItemByOwnerAndOrigin :one
-- Finds an existing Stored row to stack a new shop purchase onto. Matched by
-- origin_item_id (always "shop:<subcategory>" for a shop-bought item, never
-- a real native item id an import would use) rather than subcategory alone:
-- Buy always mints with the exact same tier/material/stats/tags for a given
-- subcategory, so any two shop-bought rows for the same subcategory are
-- byte-identical and safe to merge, but an imported item of the same
-- subcategory can carry a different tier or material and must never be
-- silently folded into a shop-bought stack's quantity. vouched_by
-- has to match too, so that a stack has one answer to who vouched for it.
SELECT * FROM canonical_items
WHERE owner_id = ? AND origin_game = ? AND origin_item_id = ? AND vouched_by = ? AND vault_state = 'Stored'
LIMIT 1;

-- name: GetStoredItemByOwnerAndShape :one
-- Finds an existing Stored row with the exact same
-- category/subcategory/tier/material/stats/tags to stack a new import of a
-- stackable-in-Minecraft item onto. Unlike GetStoredItemByOwnerAndOrigin
-- (shop purchases, which are byte-identical by construction), an imported
-- item carries real per-unit data and must be compared for genuine equality
-- before two rows can be safely merged. Rows from different games are never
-- merged, because a row checks out only to the game it came from,
-- and neither are rows that different callers vouched for.
SELECT * FROM canonical_items
WHERE owner_id = ? AND category = ? AND subcategory = ? AND tier = ?
    AND COALESCE(material, '') = COALESCE(?, '')
    AND stats_json = ? AND tags_json = ? AND origin_game = ? AND vouched_by = ?
    AND vault_state = 'Stored'
ORDER BY created_at LIMIT 1;

-- name: UpdateCanonicalItemQuantity :one
UPDATE canonical_items SET quantity = sqlc.arg(quantity) WHERE id = sqlc.arg(id) RETURNING *;

-- name: DeleteCanonicalItem :exec
DELETE FROM canonical_items WHERE id = ?;

-- name: CreditWallet :one
UPDATE wallets SET balance = balance + sqlc.arg(amount), updated_at = CURRENT_TIMESTAMP WHERE player_id = sqlc.arg(player_id) RETURNING *;

-- name: GetRequestKey :one
SELECT * FROM request_keys WHERE request_key = ?;

-- name: CreateRequestKey :exec
INSERT INTO request_keys (request_key, player_id, request_hash, response_json)
VALUES (?, ?, ?, ?);

-- name: CreateGameServer :one
INSERT INTO game_servers (id, name, game_id, secret_hash) VALUES (?, ?, ?, ?) RETURNING *;

-- name: ListGameServers :many
SELECT * FROM game_servers ORDER BY created_at, id;

-- name: GetGameServerBySecretHash :one
SELECT * FROM game_servers WHERE secret_hash = ? AND revoked_at IS NULL;

-- name: RotateGameServerSecret :execrows
UPDATE game_servers SET secret_hash = sqlc.arg(secret_hash)
WHERE id = sqlc.arg(id) AND revoked_at IS NULL;

-- name: RevokeGameServer :execrows
UPDATE game_servers SET revoked_at = CURRENT_TIMESTAMP
WHERE id = ? AND revoked_at IS NULL;

-- name: TouchGameServer :exec
UPDATE game_servers SET last_used_at = CURRENT_TIMESTAMP WHERE id = ?;

-- A player's approval of a server ends when it is revoked, or after 90 days in
-- which the server did nothing for that player, like an adapter token.
-- name: GetServerGrantForPlayer :one
SELECT * FROM server_grants
WHERE server_id = ? AND player_id = ? AND revoked_at IS NULL
  AND COALESCE(last_used_at, created_at) > datetime('now', '-90 days');

-- name: TouchServerGrant :exec
UPDATE server_grants SET last_used_at = CURRENT_TIMESTAMP
WHERE server_id = ? AND player_id = ? AND revoked_at IS NULL;

-- name: RevokeServerGrantsForServer :exec
UPDATE server_grants SET revoked_at = CURRENT_TIMESTAMP
WHERE server_id = ? AND revoked_at IS NULL;

-- name: CreateServerGrant :exec
INSERT INTO server_grants (server_id, player_id, subject_id, subject_name) VALUES (?, ?, ?, ?);

-- name: GetServerGrantForSubject :one
SELECT g.player_id, p.username
FROM server_grants g
JOIN players p ON p.id = g.player_id
WHERE g.server_id = ? AND g.subject_id = ? AND g.revoked_at IS NULL
  AND COALESCE(g.last_used_at, g.created_at) > datetime('now', '-90 days');

-- name: ListServerGrantsForPlayer :many
SELECT g.server_id, s.name AS server_name, s.game_id, g.subject_id, g.subject_name, g.created_at, g.last_used_at
FROM server_grants g
JOIN game_servers s ON s.id = g.server_id
WHERE g.player_id = ? AND g.revoked_at IS NULL AND s.revoked_at IS NULL
  AND COALESCE(g.last_used_at, g.created_at) > datetime('now', '-90 days')
ORDER BY g.created_at, g.server_id;

-- name: RevokeServerGrantsForPlayer :execrows
UPDATE server_grants SET revoked_at = CURRENT_TIMESTAMP
WHERE player_id = ? AND revoked_at IS NULL;

-- name: RevokeServerGrantForPlayer :execrows
UPDATE server_grants SET revoked_at = CURRENT_TIMESTAMP
WHERE server_id = ? AND player_id = ? AND revoked_at IS NULL;

-- name: RevokeServerGrantForSubject :execrows
UPDATE server_grants SET revoked_at = CURRENT_TIMESTAMP
WHERE server_id = ? AND subject_id = ? AND revoked_at IS NULL;

-- name: CreateServerLinkCode :one
INSERT INTO server_link_codes (code, server_id, subject_id, subject_name, expires_at)
VALUES (?, ?, ?, ?, ?)
RETURNING *;

-- A server can look up only the codes it asked for itself.
-- name: GetServerLinkCode :one
SELECT * FROM server_link_codes WHERE code = ? AND server_id = ?;

-- What a player is about to approve.
-- name: GetPendingServerLinkCode :one
SELECT c.server_id, s.name AS server_name, s.game_id, c.subject_id, c.subject_name
FROM server_link_codes c
JOIN game_servers s ON s.id = c.server_id
WHERE c.code = ? AND c.status = 'Pending' AND c.expires_at > CURRENT_TIMESTAMP
  AND s.revoked_at IS NULL;

-- Names the server and the game account as well as the code, so that nothing is
-- approved but what the player was shown. A revoked server gets no approvals.
-- name: ConfirmServerLinkCode :one
UPDATE server_link_codes SET player_id = sqlc.arg(player_id), status = 'Confirmed'
WHERE code = sqlc.arg(code) AND server_id = sqlc.arg(server_id) AND subject_id = sqlc.arg(subject_id)
  AND status = 'Pending' AND expires_at > CURRENT_TIMESTAMP
  AND EXISTS (
    SELECT 1 FROM game_servers s
    WHERE s.id = server_link_codes.server_id AND s.revoked_at IS NULL
  )
RETURNING *;

-- name: ClaimServerLinkCode :execrows
UPDATE server_link_codes SET status = 'Claimed'
WHERE code = ? AND status = 'Confirmed';

-- The server_link_codes half of the sweep that ExpireStaleDeviceLinks does.
-- name: ExpireStaleServerLinkCodes :execrows
UPDATE server_link_codes SET status = 'Expired'
WHERE status IN ('Pending', 'Confirmed') AND expires_at < sqlc.arg(now);

-- name: ListUnblockedMods :many
SELECT mod_id FROM unblocked_mods WHERE game_id = ?;

-- name: UnblockMod :exec
INSERT INTO unblocked_mods (game_id, mod_id) VALUES (?, ?)
ON CONFLICT (game_id, mod_id) DO NOTHING;

-- name: BlockMod :exec
DELETE FROM unblocked_mods WHERE game_id = ? AND mod_id = ?;
