-- +goose Up
-- Defense-in-depth for issue #63: SessionsHandler.Create's transactional
-- check is the primary guard against a second Active checkout session for
-- the same (player, game), and today's SetMaxOpenConns(1) pool (see
-- cmd/vault/main.go) serializes all DB access so there is no real TOCTOU
-- window within it. This partial unique index makes "more than one Active
-- session per (player, game)" structurally impossible at the schema level
-- too, so the guarantee still holds if that pool is ever widened (Phase 1.5
-- is explicitly about server-side hardening).
CREATE UNIQUE INDEX checkout_sessions_one_active_per_player_game_idx
    ON checkout_sessions(player_id, game_id) WHERE status = 'Active';

-- +goose Down
DROP INDEX checkout_sessions_one_active_per_player_game_idx;
