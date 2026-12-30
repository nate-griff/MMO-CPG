# Sign-in with Discord, passkeys, or both

Date: 2026-12-30
Status: built for [#196](https://github.com/nate-griff/MMO-CPG/issues/196). Amends Decisions #4 (Discord only).

## Decided by the maintainer

- An account signs in with Discord only, passkeys only, or both.
- Recovery codes cover lost passkeys.
- An administrator approves each new passkey account.
- Joining a passkey account to an older Discord account comes later, with an administrator's help ([#229](https://github.com/nate-griff/MMO-CPG/issues/229)).
- The domain stays as it is for a long while. A later move gets a window in which old passkeys still work and players are asked to make new ones.

## Accounts

`players.id` is the account. `players.discord_id` is optional.

An account is in if any of these holds: it is an administrator (`ADMIN_DISCORD_IDS` or `ADMIN_PLAYER_IDS`), it was approved (`players.allowed_at`), or its Discord ID is in `allowed_players`, which also holds IDs approved before their first sign-in.

A new passkey account has no `players` row until it is approved. It is a row in `account_requests` with its passkey and recovery codes, at most 100 at a time, dropped after 30 days without a try.

## Passkeys

- Made and used with user verification required, since a passkey is the only thing shown.
- No attestation. The vault takes the public key from the browser and checks every later signature with it (ES256 or RS256).
- Each passkey records the domain it was made for, and an account can hold up to 10. That is what a later domain move needs.
- The admin site is on a sibling host name, so the domain lists both sites at `/.well-known/webauthn` (Related Origin Requests).

## Recovery codes

Eight per account, 16 characters each, one use, stored hashed. Shown when an account gets its first passkey, and replaced on request.

## Adding a second way in

From the Account tab. Discord can be added to a passkey account unless that Discord account already has a vault. Passkeys can be added to any account. A passkey can be removed unless it is the only way in; removing one signs other browsers out. Removing Discord from an account is not offered. Adding a passkey or Discord, and making new recovery codes, need a sign-in from the last ten minutes; the Account tab offers to sign in again.
