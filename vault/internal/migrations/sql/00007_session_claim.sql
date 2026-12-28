-- +goose Up
-- claim_id names the one game client that is handing out this session's
-- items. NULL means nobody has claimed it: a session no game has picked up
-- yet, or one held by an older adapter that does not know about claims.
-- Without it two clients on the same account could both hand out the same
-- Active session's items, or one could return them to the vault while the
-- other was still handing them out.
ALTER TABLE checkout_sessions ADD COLUMN claim_id TEXT;

-- +goose Down
ALTER TABLE checkout_sessions DROP COLUMN claim_id;
