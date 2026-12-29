# Adapter conformance checks

Automated checks for the [adapter requirements](superpowers/specs/2026-12-28-adapter-requirements-design.md) (draft). They run over the vault's HTTP API with a linked adapter token and no game:

```
cd vault
go test ./internal/api/ -run Conformance -v
```

They are part of `go test ./...`, so Vault CI runs them.

## What a pass means

The vault answers as the rules assume, using that game's catalog. A pass **does not** mean an adapter follows the rules. What an adapter does inside its game still needs its own tests, and a tier is earned only when the adapter passes every check in the spec.

## Adding a game

1. Add the game's migration: catalog rows, import rules and shop prices.
2. Add one entry to `conformanceGames` in `vault/internal/api/adapter_conformance_test.go`: a tool with durability, a stackable item, its shop subcategory and an enchantment id.
3. Run the command above.

The checks run for Minecraft and for a made-up game seeded by the test.

## Covered (the vault's half only)

| Rule | What is checked |
|---|---|
| CON-1 | Preview writes nothing and gives one verdict per item; unknown items and a full vault are refused at preview; import can still refuse afterwards, naming the item and why |
| CON-2 | A claim answers `claimed: true`; a second claim id gets 409; an unknown session 404 |
| CON-3 | `quantity: 0` consumes; an item left out, or sent without `quantity`, returns in full |
| CON-4 | `unconfirmed: true` locks the item |
| CON-5 | The reported remainder stays in the vault |
| CON-6 | A closed session refuses heartbeats. The silence timeouts are tested in `vault/internal/reconcile` |
| CON-7 | 200 and a safe repeat, 400, 404, and both 409 answers. A late report for locked items is not checked here; it is tested in `vault/internal/api/sessions_late_reconcile_test.go` |
| CON-9 | A checked-out item cannot be checked out again or sold, and a second session is refused |
| CON-11, CON-12 | A session read returns the catalog's native id, wear and `enchant:` tags, over two trips |
| NET-5 | A request over 1 MiB gets 400 and imports nothing |
| AUTH-7 | A link code has 16 hex characters, works once, expires, and starting a link is rate limited |

For SAFE-5, the CON-2 check covers the vault's claim lock, not the adapter's local record.

## Not covered

These are about what happens inside the game or on the player's machine, so they need the adapter's own tests or a review:

- **Networking:** NET-1, NET-2, NET-3, NET-4
- **Crash safety:** SAFE-1, SAFE-2, SAFE-3, SAFE-4, SAFE-5
- **Threading and feedback:** THR-1, THR-2, THR-3, THR-4
- **Sign-in:** AUTH-1, AUTH-2, AUTH-3, AUTH-4, AUTH-5
- **Platform:** PLAT-1, PLAT-2, PLAT-3, PLAT-4, PLAT-5, PLAT-6
- **The adapter's side of the rules above:** for example removing before importing (CON-1), checking the claim answer (CON-2), reporting every item (CON-3), giving only what fits (CON-5) and heartbeating every 60 seconds (CON-6)

Not checked here for other reasons:

- **CON-8** (retry only under a request key): the vault's half, that a repeated key acts once and a key reused for anything else gets 409, is tested in `vault/internal/api/requestkey_test.go`. Saving and resending requests is the adapter's job.
- **CON-10** (leave a stack the vault cannot keep in the game) is adapter behavior, and the spec marks part of it as waiting on vault work.
- **AUTH-6** is a vault rule, tested in `vault/internal/api/adaptertoken_access_test.go` (what a token can reach, expiry, revoke) and `gamescope_test.go` (one game per token). An adapter only has to send its `gameId` to `link/start`.
- **Third-class** games move value without items, which the vault does not support yet.
