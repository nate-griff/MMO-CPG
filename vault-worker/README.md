# Vault on Cloudflare Workers

The vault: one Worker and one SQLite Durable Object. It holds every player's
items and coins, and serves the dashboard and the API that the mods use.
It is hosted on Cloudflare, or [in a container without it](selfhost/README.md).

## Layout

- `src/worker.ts`: hosts, cross-site check, sign-in, static dashboard apps.
- `src/accounts.ts`, `src/discord.ts`, `src/webauthn.ts`: accounts and the two
  ways to sign in. The passkey routes are in `src/routes/signin.ts`.
- `src/vault.ts`: the Durable Object. It owns the database.
- `src/forward.ts`: the dev site's admin address. Production does not use it.
- `src/routes/`: one file per area, each exporting `routes`.
- `src/router.ts`: the `Route` and `Ctx` types, and who each `access` lets in.
- `src/sweep.ts`: the timed cleanup of abandoned checkouts.
- `migrations/`: the schema and the seeded catalog and prices, applied in order
  when the object starts. Never edit a shipped one. Only the part above
  `-- +goose Down` runs.
- `selfhost/`: the container for hosting without Cloudflare.
- `test-entry/`: test-only routes. It is never deployed.

## Rules for a route

- A handler gets `Ctx`. Every write goes inside `ctx.tx`. `return` commits and
  only `throw` rolls back, so throw `HttpError` to refuse part-way.
- No `await` inside `ctx.tx`. Read the body first.
- Released mods read the error text, status codes and JSON field names, so do not
  change them.

## Sign-in

An account signs in with Discord, with passkeys, or with both. A new one waits
for an administrator either way. Recovery codes cover a lost passkey. Adding a
way in, unlinking Discord or making new codes needs a sign-in from the last ten
minutes. Discord can be unlinked once the account has a passkey; an
administrator named only in `ADMIN_DISCORD_IDS` adds their account ID to
`ADMIN_PLAYER_IDS` first.

A passkey is tied to a domain: `WEBAUTHN_RP_ID`, or the player site's host name.
The admin site has another host name, so the vault lists both sites at
`/.well-known/webauthn` (Related Origin Requests). Chrome, Safari and Firefox
152 or newer read it. Where `WEBAUTHN_RP_ID` is a domain above both sites, no
browser needs the list. Changing the domain leaves existing passkeys working
only while the old address still serves the list with the new site in it, so
keep the old one up until players have added new passkeys.

Passkeys need HTTPS or `localhost`, so the admin site at `127.0.0.1` in local
development signs in with Discord only.

An administrator without Discord is named by account ID. Make the account on the
player site, copy the ID it shows into `ADMIN_PLAYER_IDS`, deploy, then sign in.

## Headers, limits and the admin log

- Every answer carries the headers in `src/headers.ts`, including a content
  security policy. A page that loads anything from another site needs that site
  added there.
- Link codes, a mod's polling, sign-ins and new passkey accounts are limited by
  client address, read from `CF-Connecting-IP`. Cloudflare sets it. A vault run without
  Cloudflare must have its proxy set that header, and overwrite any the client
  sent, or all clients share one allowance.
- Every change on the admin site is recorded in `admin_log`, shown on its
  **Log** tab. A new admin route that writes calls `logAdmin` in its
  transaction.

## Backups

The admin site downloads and restores the whole vault: see
[docs/backups.md](../docs/backups.md). `src/backupformat.ts` takes every table it
is not told to leave out, so a new table is backed up without further work. Add
it to `left` there only if it holds sign-ins or one-time codes.

## Moderation

On the admin site's **Players** tab, **Look** shows a player's vault, coin
history and checkouts. An administrator can suspend them there: the vault then
refuses them on the dashboard and in games, keeps everything they have, and
still takes back items already out in a game. **Remove** takes them off the list
instead. Neither changes their items or coins.

## Selling limits

A player can sell 2,000 items a minute, 10,000 items an hour and 500,000 coins'
worth an hour, across every game, each counted over the time just past
(`src/selllimit.ts`). An administrator changes the three in the economy config.
The coin limit cannot be set below the highest price the shop pays, and no price
can be set above it.

- A sale from the vault over a limit is refused (400); the player sells fewer or
  waits.
- A sale straight from the game is answered 429, because the items have already
  left the inventory. A mod keeps it and sends it again with the same request
  key. A stack over a limit by itself goes through once nothing else counts
  against that limit, so none is stuck for good.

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
it or [run the container](selfhost/README.md). For live reload of the dashboard, also run `npm run dev` in `../dashboard`.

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
| `ADMIN_PLAYER_IDS` | variable | Optional: account IDs of administrators without Discord |
| `WEBAUTHN_RP_ID` | variable | Optional: the passkey domain, if not the player host name |
| `CLOUDFLARE_API_TOKEN` | secret | Token from the "Edit Cloudflare Workers" template, limited to one account and one zone |

Before the first deploy:

- In the Discord application, add `<address>/auth/discord/callback` as a
  redirect for both addresses.
- Allow only `v*` tags to use the `production` environment.
- Check that neither host name has a DNS record yet. The deploy creates them.
- Put the access rule (Cloudflare Access) on the admin host name only, with no
  wildcard that covers the player host name.
- Keep Bot Fight Mode off for the player host name, or the mods are blocked.

## Dev site

Every push to `main` deploys through `.github/workflows/deploy-dev.yml`, once
the tests pass, to a second pair of Workers with their own data:

| Address | Worker |
|---------|--------|
| `https://mmo-cpg-vault-dev.<subdomain>.workers.dev` | the vault (`wrangler.devsite.jsonc`) |
| `https://mmo-cpg-vault-dev-admin.<subdomain>.workers.dev` | passes to it (`wrangler.devsite-admin.jsonc`) |

`X-Vault-Version` on `/healthz` is `main-<commit>`. Its settings are in the
GitHub environment `dev`, and nothing is deployed while `WORKERS_SUBDOMAIN` is
empty.

| Name | Kind | What it is |
|------|------|------------|
| `WORKERS_SUBDOMAIN` | variable | The account's workers.dev name, under Workers & Pages in Cloudflare |
| `DISCORD_CLIENT_ID` | variable | A Discord application, best a separate one for dev |
| `CLOUDFLARE_ACCOUNT_ID` | variable | The account to deploy to |
| `DISCORD_CLIENT_SECRET` | secret | That application's client secret |
| `ADMIN_DISCORD_IDS` | secret | Administrators' Discord user IDs, comma separated |
| `CLOUDFLARE_API_TOKEN` | secret | Token from the "Edit Cloudflare Workers" template |

Before the first deploy:

- In the Discord application, add `<address>/auth/discord/callback` as a
  redirect for both addresses.
- Allow only `main` to use the `dev` environment.

There is no Cloudflare Access rule in front of the admin address: only the
accounts in `ADMIN_DISCORD_IDS` or `ADMIN_PLAYER_IDS` get in. `ADMIN_PLAYER_IDS`
and `WEBAUTHN_RP_ID` are optional here too. A token from the template can also
change the production Worker. After the first deploy, it can be replaced by one
scoped to the two dev Workers only.
