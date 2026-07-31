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
