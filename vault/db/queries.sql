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
SELECT * FROM canonical_items WHERE owner_id = ? ORDER BY created_at;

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
INSERT INTO wallet_transactions (id, player_id, amount, balance_after, reason)
VALUES (?, ?, ?, ?, ?)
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
INSERT INTO adapter_tokens (token_hash, player_id, label) VALUES (?, ?, ?) RETURNING *;

-- name: GetAdapterTokenByHash :one
SELECT * FROM adapter_tokens WHERE token_hash = ? AND revoked_at IS NULL;

-- name: TouchAdapterToken :exec
UPDATE adapter_tokens SET last_used_at = CURRENT_TIMESTAMP WHERE token_hash = ?;

-- name: CreateDeviceLink :one
INSERT INTO device_links (code, expires_at) VALUES (?, ?) RETURNING *;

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
    (id, owner_id, category, subcategory, tier, material, stats_json, quantity, origin_game, origin_item_id, tags_json)
VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
RETURNING *;

-- name: ListShopListings :many
SELECT * FROM shop_listings WHERE game_id = ? ORDER BY subcategory;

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

-- name: UpdateCheckoutSessionReconciled :exec
UPDATE checkout_sessions SET status = 'Reconciled', ended_at = CURRENT_TIMESTAMP WHERE id = ?;
