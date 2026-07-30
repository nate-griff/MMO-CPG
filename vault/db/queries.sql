-- name: CreatePlayer :one
INSERT INTO players (id, discord_id, username, avatar_url)
VALUES (?, ?, ?, ?)
RETURNING *;

-- name: GetPlayerByDiscordID :one
SELECT * FROM players WHERE discord_id = ?;

-- name: GetPlayerByID :one
SELECT * FROM players WHERE id = ?;

-- name: ListItemsByOwner :many
SELECT * FROM canonical_items WHERE owner_id = ? ORDER BY created_at;
