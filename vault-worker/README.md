# Vault on Cloudflare Workers

One Worker and one SQLite Durable Object. It serves the same API as the Go vault
in `../vault`, so mods need no new address scheme.

## Layout

- `src/worker.ts`: hosts, cross-site check, sign-in, static dashboard apps.
- `src/vault.ts`: the Durable Object. It owns the database.
- `src/routes/`: one file per area, each exporting `routes`.
- `src/router.ts`: the `Route` and `Ctx` types, and who each `access` lets in.
- `src/sweep.ts`: the timed cleanup of abandoned checkouts.
- `migrations/`: schema added on top of the Go migrations. Never edit a shipped one.
- `test-entry/`: test-only routes. It is never deployed.

## Rules for a route

- A handler gets `Ctx`. Every write goes inside `ctx.tx`. `return` commits and
  only `throw` rolls back, so throw `HttpError` to refuse part-way.
- No `await` inside `ctx.tx`. Read the body first.
- Error text, status codes and JSON field names match the Go vault exactly.

## Tests

    npm ci
    npm test            # black-box tests against the Worker (wrangler dev)
    npm run test:go     # the same tests against the Go vault
    npm run typecheck

`PORT_BASE` (default 8700) moves the ports, so two runs can share a machine.
Tests talk to a vault only over HTTP, plus seeding through `test/harness.mjs`.
