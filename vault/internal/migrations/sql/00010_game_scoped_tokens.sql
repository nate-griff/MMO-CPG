-- +goose Up
-- A link belongs to one game (AUTH-6): the vault refuses its token on another
-- game's routes and sessions. Every link made before this was made by the
-- Minecraft mod, the only adapter there was, so nobody has to link again.
ALTER TABLE adapter_tokens ADD COLUMN game_id TEXT NOT NULL DEFAULT 'minecraft' CHECK (game_id <> '');
ALTER TABLE device_links ADD COLUMN game_id TEXT NOT NULL DEFAULT 'minecraft' CHECK (game_id <> '');

-- +goose Down
-- The older schema cannot say which game a link is for, so links to any other
-- game end here instead of becoming Minecraft ones.
DELETE FROM adapter_tokens WHERE game_id <> 'minecraft';
DELETE FROM device_links WHERE game_id <> 'minecraft';
ALTER TABLE device_links DROP COLUMN game_id;
ALTER TABLE adapter_tokens DROP COLUMN game_id;
