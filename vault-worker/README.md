# Vault on Cloudflare Workers

The vault: one Worker and one SQLite Durable Object. It holds every player's
items and coins, and serves the dashboard and the API that the mods use.

## Layout

- `src/worker.ts`: hosts, cross-site check, sign-in, static dashboard apps.
- `src/vault.ts`: the Durable Object. It owns the database.
- `src/routes/`: one file per area, each exporting `routes`.
- `src/router.ts`: the `Route` and `Ctx` types, and who each `access` lets in.
- `src/sweep.ts`: the timed cleanup of abandoned checkouts.
- `migrations/`: the schema and the seeded catalog and prices, applied in order
  when the object starts. Never edit a shipped one. Only the part above
  `-- +goose Down` runs.
- `test-entry/`: test-only routes. It is never deployed.

## Rules for a route

- A handler gets `Ctx`. Every write goes inside `ctx.tx`. `return` commits and
  only `throw` rolls back, so throw `HttpError` to refuse part-way.
- No `await` inside `ctx.tx`. Read the body first.
- Released mods read the error text, status codes and JSON field names, so do not
  change them.

## Tests

    npm ci
    npm test                                   # starts a vault and tests it
    node test/run.mjs test/shop.test.mjs       # one file
    npm run typecheck

Needs Node 22.18 or newer. `PORT_BASE` (default 8700) moves the ports, so two
runs can share a machine. Tests talk to the vault only over HTTP, plus
seeding through `test/harness.mjs`. `migrations.test.mjs` and `unit.test.mjs`
also check the SQL and the arithmetic directly.

## Running it on your machine

    npm ci
    npm run assets                     # builds the dashboard into public/
    cp .dev.vars.example .dev.vars     # then fill in the Discord settings
    npm run dev

Players sign in at `http://localhost:8080`, which is also the mods' default
address. The admin site is the same server at `http://127.0.0.1:8080`. The data
is in `.wrangler/`. This is for development: to host a vault for others, deploy
it. For live reload of the dashboard, also run `npm run dev` in `../dashboard`.

## Deploying

A `v*` tag deploys through `.github/workflows/deploy-worker.yml`. All settings
are in the GitHub environment `production`; change them there, not in the
Cloudflare dashboard, since the next deploy replaces them.

| Name | Kind | What it is |
|------|------|------------|
| `BASE_URL` | variable | Player address, such as `https://vault.example.com` |
| `ADMIN_BASE_URL` | variable | Admin address, a different host name |
| `DISCORD_CLIENT_ID` | variable | The Discord application's client ID |
| `CLOUDFLARE_ACCOUNT_ID` | variable | The account to deploy to |
| `DISCORD_CLIENT_SECRET` | secret | The Discord application's client secret |
| `ADMIN_DISCORD_IDS` | secret | Administrators' Discord user IDs, comma separated |
| `CLOUDFLARE_API_TOKEN` | secret | Token from the "Edit Cloudflare Workers" template, limited to one account and one zone |

Before the first deploy:

- In the Discord application, add `<address>/auth/discord/callback` as a
  redirect for both addresses.
- Allow only `v*` tags to use the `production` environment.
- Check that neither host name has a DNS record yet. The deploy creates them.
- Put the access rule (Cloudflare Access) on the admin host name only, with no
  wildcard that covers the player host name.
- Keep Bot Fight Mode off for the player host name, or the mods are blocked.
