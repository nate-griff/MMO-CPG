# Vault on Cloudflare Workers (v0.4.0): design and plan

**Status:** draft for review. No port code is written yet. Six choices are open (section 2); this document assumes the proposed answer to each.

**Starting point:** `main` at `1a607de` (v0.3.0) and the trial on `claude/trial-vault-durable-object` (`experiments/vault-do/README.md`). The trial's later run on real Cloudflare is not in that README; its figures are in section 3.2.

## 1. Goal

Run the whole vault as one Cloudflare Worker backed by a SQLite Durable Object, with production at:

- `https://mmo-cpg.n8-g.com` for players, mods and game servers
- `https://mmo-cpg-admin.n8-g.com` for administration

The released Minecraft and Stardew Valley mods keep working by changing only the vault address.

**Not in v0.4.0:** new game features, a data import from the Go vault, federation, a staging deployment, a restore-from-backup button.

## 2. Open choices (all undecided)

| # | Choice | Proposed | If answered differently |
|---|---|---|---|
| D1 | What happens to the Go vault | Retire it once the Worker passes the same tests. Self-hosters deploy to their own Cloudflare account | Keeping both means every vault change is written and tested twice, and task 9 is dropped |
| D2 | Scope | Everything the vault does now, same API | A smaller first cut leaves mods or dashboard pages failing on the new address |
| D3 | Who can sign in | A Discord ID allowlist for players | Open sign-in: drop `PLAYER_DISCORD_IDS` (section 6.3) |
| D4 | Admin protection | Cloudflare Access in front, plus the existing admin sign-in | Access only: the Worker must then validate the Access token itself |
| D5 | Existing data | Start empty | Carrying over needs an export and import tool and a task before first use |
| D6 | Deploys | A `v*` tag deploys from GitHub Actions | By hand: drop the deploy job, keep `wrangler deploy` |

One design default sits under these: **one Durable Object holds the whole vault** (section 3.2).

**D1 reverses a recorded decision.** The wiki's Decisions #9 (Go, one static binary) and Architecture section 5 (self-host with one `.env`, "run one command") both change. A self-hoster would need a Cloudflare account. SQLite Durable Objects are available on the free plan (1 GB per object against 10 GB on Workers Paid), so this can cost a small self-hoster nothing. The free daily allowances (100,000 requests, 100,000 rows written, shared by the whole account) stop the vault until 00:00 UTC when used up, and a linked Minecraft client polls its balance every 5 seconds, so 100,000 requests is about 140 player-hours a day. The trial also ran on a self-hosted `workerd`, but workerd marks its on-disk Durable Object storage experimental, so this is not offered as a supported way to self-host.

## 3. Design

### 3.1 Parts

```
player host ─┐                        ┌─> static assets (player/ or admin/)
             ├─> Worker (router) ─────┤
admin host ──┘   Discord OAuth calls  └─> Durable Object "vault" (all data, all rules)
```

- **Worker:** picks the surface by hostname, serves static files, talks to Discord, passes API calls to the object. Any other hostname gets 404.
- **Durable Object:** every read and write, sessions, rate limiting, the sweeper alarm.
- `workers_dev: false` and `preview_urls: false`, so the admin surface has no second address that skips Access.

### 3.2 One object

The vault's guarantees (no duplicated item, no doubled coin) come from one writer doing one transaction at a time. One object keeps that. Splitting by player would put purchases, server grants and admin views across objects, with no transaction spanning them.

The cost: one location and one thread. All 36 trial tests passed on real Cloudflare (29 December). Measured there from the maintainer's test VM: 730 requests a second at 64 concurrent players with p95 141-168 ms, mostly network time, and about 55 ms for a read and 60-110 ms for a write with one player. No ceiling was found. The same 5-second poll keeps the object awake while anyone plays, which fits the paid plan at this scale. Create the object with location hint `enam` (eastern North America). An object's location cannot be changed by editing a setting later.

### 3.3 Layout

```
vault-worker/
  wrangler.jsonc
  migrations/          the vault's SQL, then new numbered files
  src/index.ts         hostname routing, assets, Discord
  src/vault.ts         the Durable Object, API routing, alarm
  src/{auth,origin,ratelimit,http,db}.ts
  src/{checkout,import,shop,wallet,link,admin,sweep}.ts
  test/                black-box tests (HTTP only) and Durable Object tests
  test-entry/          seeding and inspection routes, never deployed
```

`dashboard/` is unchanged apart from its dev proxy. While the Go vault exists, migrations are generated from `vault/internal/migrations/sql` as the trial did, so the two cannot drift. They move here when Go is removed. A shipped migration is still never edited.

The port is GPL-3.0, like the code it comes from.

### 3.4 New tables

- `web_sessions` (token hash, player id, expiry) for dashboard sign-in. The old `sessions` table from migration 1 is left unused.
- `meta` (key, value) for the last sweep time (section 5, trap 6).

## 4. What must be rebuilt

53 routes across the two hosts. The trial covers 8 of them, and their authentication by mod token and game server.

### 4.1 Player host

| Route | Caller | In trial |
|---|---|---|
| `GET /healthz` | anyone | behind a trial key |
| `GET /auth/discord/login`, `GET /auth/discord/callback`, `POST /auth/logout` | browser | no |
| `POST /api/adapter/link/start` (rate limited), `POST /api/adapter/link/poll` | mod, no credential | no |
| `GET /api/shop/{gameId}`, `GET /api/mods/{gameId}` | anyone | no |
| `POST /api/server/link/start` (rate limited), `POST /api/server/link/poll` | game server | no |
| `GET /api/server/players/{subjectId}`, `POST /api/server/players/{subjectId}/unlink` | game server | no |
| `POST /api/players/me/link-device`, `POST …/link-device/preview` | signed in | no |
| `GET /api/players/me/links`, `DELETE /api/players/me/links/{serverId}` | signed in | no |
| `POST /api/players/me/adapter-tokens/revoke` | signed in | no |
| `POST /api/players/me/vault-capacity/purchase` | signed in | no |
| `GET /api/players/me`, `GET …/wallet`, `GET …/vault-capacity` | any player credential | no |
| `GET /api/players/me/items` (`?gameId=`) | any player credential | yes |
| `POST /api/players/me/items/import`, `…/preview`, `…/hold` | any player credential | no |
| `GET /api/players/me/sessions/active` | any player credential | yes |
| `POST /api/games/{gameId}/eligibility` | any player credential | yes |
| `POST /api/sessions`, `GET /api/sessions/{id}`, `POST …/claim`, `…/heartbeat`, `…/reconcile` | any player credential | yes |
| `POST /api/shop/{gameId}/buy`, `…/sell`, `…/sell-direct` | any player credential | no |

"Any player credential" is a dashboard session, a mod token (`Bearer`) or a game server (`Server` plus `X-Vault-Player`).

### 4.2 Admin host

All but the three `/auth` routes need a session whose Discord ID is in `ADMIN_DISCORD_IDS`.

- `GET /auth/discord/login`, `GET /auth/discord/callback`, `POST /auth/logout`
- `GET`, `PUT /admin/economy-config`
- `GET`, `PUT /admin/game-item-mappings/{gameId}`
- `GET`, `PUT /admin/shop/{gameId}`
- `GET /admin/locked-items`, `POST /admin/locked-items/{id}/resolve`
- `GET`, `POST /admin/servers`, `POST /admin/servers/{id}/rotate`, `POST /admin/servers/{id}/revoke`
- `GET /admin/mods/{gameId}`, `POST /admin/mods/{gameId}/{modId}/block`, `…/unblock`

### 4.3 Behaviour that is not a route

| Behaviour | Today | On the Worker |
|---|---|---|
| Dashboard session | cookie `session`, 24 h, HttpOnly, SameSite=Lax, Secure, new token at sign-in | same cookie; store only a hash of the token |
| OAuth state | in the session store | short-lived HttpOnly cookie, so an anonymous visit writes nothing |
| Mod tokens and server approvals | expire after 90 idle days | same queries |
| Link codes | 16 hex characters, 10 minutes, single use; a server code cannot become a player token | same |
| Link rate limits | burst 5, then 1 per 10 s; by client IP (mods) and by server plus player (servers) | token bucket in the object's memory; IP from `CF-Connecting-IP` |
| Retried requests | `Idempotency-Key` on import, hold, buy, sell, sell-direct; `X-Request-Keys: 1` on every response | same; keys are never pruned |
| Cross-site writes | Go's `CrossOriginProtection` | reimplemented (trap 3) |
| Body limit | 1 MiB | counted while reading |
| Trade limits | 64 items per import, 64 held items, quantity 10,000 | same |
| Admin save conflicts | `ETag` and `If-Match`, 409 | same |
| Abandoned checkouts | checked every 60 s. 5 min after the last heartbeat, items go to Locked; 1 h with no heartbeat at all, items go back to the vault | alarm, set only while something is checked out |
| Old link codes and sessions | swept on a timer | expiry checked on read; old rows deleted on the next write |
| Static pages | two React apps in separate embeds, single-page fallback, unknown `/api/` paths 404 | Workers static assets with `run_worker_first`, `player/` and `admin/` folders |
| Logs | stdout; admin actions and held items logged | Workers observability on; never log a secret or token |

The CI check that admin code never reaches the player bundle moves with the split script.

## 5. Porting traps

Each of these gets a test that fails if it is done the obvious, wrong way.

1. **`return` commits.** In Go an early return rolls back. In `transactionSync` only a `throw` does. Import preview relies on rollback: it writes the items and then throws them away, so the port must throw on purpose. Claim on the wrong game must also roll back.
2. **No `await` inside a transaction.** Read the body and hash tokens first. The admin `ETag` is computed inside the transaction, so use the synchronous `node:crypto` hash (`nodejs_compat`), not `crypto.subtle`.
3. **Cross-origin check.** Allow `GET`, `HEAD`, `OPTIONS`. With `Sec-Fetch-Site`, allow only `same-origin` and `none`, or an `Origin` equal to the surface's base URL. Without it, allow a request with no `Origin` (the mods), or an `Origin` whose host matches or that equals the base URL. Otherwise 403.
4. **Mods believe only the vault.** A response without `X-Request-Keys` to a change or a failure is treated as no answer, so every response from the Worker or object carries it, including 401, 429 and 500. Errors stay plain text, never HTML.
5. **401 and 403 mean "unlinked" to the Stardew mod**, even from something in front of the vault. No Access policy, WAF rule or bot challenge may cover the player host.
6. **Restart grace.** Go delays locking for 5 minutes after it starts, so an outage does not lock live checkouts. A Durable Object restarts often, so "when it started" says nothing. Store the last sweep time; if a sweep is more than 2 intervals late, give sessions the same grace.
7. **Times.** Store UTC as `YYYY-MM-DD HH:MM:SS` everywhere, because queries compare text with `CURRENT_TIMESTAMP`. Return RFC 3339 in JSON, as Go does.
8. **Numbers.** Go checks 64-bit overflow. JavaScript loses precision above 2^53, so reject any price, balance, quantity or slot count that is not a safe integer, on the way in and after arithmetic.
9. **JSON strictness.** Go matches field names regardless of case and ignores unknown ones. The port matches case exactly. The mods and dashboard already send exact names.
10. **`TEMP` tables** are refused (migration 14). The trial rewrites it.
11. **Deploys are not instant.** An active object can run old code for up to 5 minutes after a deploy, while the Worker and assets are new. Keep the Worker-to-object interface backward compatible by one release. A forced restart drops the rate-limit buckets, which is fine.
12. **Secrets, not variables, for ID lists.** `wrangler deploy` replaces variables set in the Cloudflare dashboard; secrets survive.
13. **Discord from Workers.** Outbound calls share Cloudflare addresses, and Discord may rate limit them. This is unverified, so sign-in is deployed and tried early (task 3).
14. **Foreign keys.** The Go vault turns them on. Test that the object enforces them.
15. **Method errors.** Go answers 405 to a wrong method on a known route; unknown `/api/` paths answer 404, which mods use to spot an older vault. Keep both.

## 6. Configuration, deploy and what the maintainer creates

### 6.1 Settings

| Name | Kind | Value |
|---|---|---|
| `BASE_URL` | variable | `https://mmo-cpg.n8-g.com` |
| `ADMIN_BASE_URL` | variable | `https://mmo-cpg-admin.n8-g.com` |
| `DISCORD_CLIENT_ID` | variable | from the Discord application |
| `DISCORD_CLIENT_SECRET` | secret | from the Discord application |
| `ADMIN_DISCORD_IDS` | secret | comma-separated Discord IDs; empty means no admin |
| `PLAYER_DISCORD_IDS` | secret | comma-separated Discord IDs; admins are always allowed; empty means only admins |

`PORT`, `ADMIN_PORT`, `DB_PATH` and `CLIENT_IP_HEADER` disappear.

### 6.2 To create, by the maintainer

1. **Discord application:** add the redirect URIs `https://mmo-cpg.n8-g.com/auth/discord/callback` and `https://mmo-cpg-admin.n8-g.com/auth/discord/callback`, and have the client secret to hand.
2. **Cloudflare API token** from the "Edit Cloudflare Workers" template, limited to the one account and the `n8-g.com` zone. Add it and the account ID as secrets of a GitHub environment (`production`) restricted to `v*` tags.
3. **DNS:** nothing to add. Custom domains in `wrangler.jsonc` create the records and certificates. Check that neither name already has a record.
4. **Access:** one application on the admin hostname only. Check that no wildcard application covers the player hostname.
5. **Bot protection:** check that Bot Fight Mode and similar challenges do not apply to the player hostname. On some plans this is a zone-wide switch.
6. **Worker secrets:** set the three secrets above with `wrangler secret put` after the first deploy.

The Cloudflare account was not inspected while writing this, so items 3 to 5 are unchecked.

### 6.3 Player allowlist

Checked at sign-in and on every request that resolves to a player (session, mod token, server grant), so removing an ID takes effect at once. A refused sign-in gets a plain "this vault is invite-only" page, creates no player row, and logs the refused Discord ID so it can be added.

This is new behaviour. Today any Discord account can sign in.

### 6.4 Deploy

`release.yml` gains a `worker` job, after the tests, that builds the dashboard, splits it and runs `wrangler deploy`, with the tag returned in an `X-Vault-Version` header on `GET /healthz`. It runs for every `v*` tag, pre-releases included, and by hand (`workflow_dispatch`). There is one environment, so a tag goes straight to production. The `docker-image` job is removed with the Go vault; images already published stay.

Rollback is `wrangler rollback` for code. Migrations only go forward. Durable Objects keep 30 days of point-in-time recovery, but restoring needs code that this release does not include.

## 7. Tests

1. **Black-box suite, written against the Go vault first.** HTTP only, growing from the trial's 36 tests to every route and every trap above. It must pass on Go before the matching TypeScript is written, then pass on the Worker. Go is the reference until task 9.
2. **Durable Object tests** (`@cloudflare/vitest-pool-workers`): alarms, restart, migrations from empty, rollback.
3. **Randomised overlap and crash tests** from the trial: no duplicated or lost item, no coin created.
4. **Adapter tests.** Minecraft CI, Stardew CI and the cloud play test build and run the Go vault, and seed or read its database file (`vault/cmd/testseed`, `scripts/servertest/harness.py`, `scripts/playtest/`). Each moves to `wrangler dev` with the test-only entry for seeding, and must pass before Go is removed.
5. **The deploy bundle holds no test route.** CI fails if the built Worker contains `/__test/`.
6. **On production, after the first deploy:** sign in on both hosts, link each mod, one checkout round trip, one purchase, an Access check from a private window, and `curl` of the admin paths on the player host expecting no admin data.

Game playtesting stays with the maintainer, as planned for the following week. A new custom domain can take a few minutes to answer everywhere, so the first checks wait for it.

## 8. Plan

Work lands as one PR per task, each with the usual merge review. Nothing deploys until a tag exists.

| # | Task | Done when |
|---|---|---|
| 1 | Black-box suite against the Go vault for every route | Passes on Go in CI |
| 2 | `vault-worker/` skeleton: config, migrations, hostname routing, static assets, `healthz`, deploy job | Worker CI green; both apps load under `wrangler dev` |
| 3 | Discord sign-in, sessions, allowlist, cross-origin check; first deploy | Sign-in works on both production hosts |
| 4 | Checkout, claim, heartbeat, reconcile, sweeper, moved over from the trial and hardened | Suite's session tests and fuzz tests pass |
| 5 | Import, preview, hold, shop, wallet, slots, retried requests | Suite passes, rollback and overflow tests included |
| 6 | Mod and game-server linking, rate limits | Suite passes |
| 7 | Admin routes | Suite passes; the admin app works against the Worker |
| 8 | Move adapter CI and play test onto the Worker | All green |
| 9 | Remove the Go vault, Dockerfile and compose file; update README, RELEASING, AGENTS and contributor docs; list wiki changes for approval | No Go left; docs describe the Worker |
| 10 | Release v0.4.0 | Tag deploys; section 7 item 6 passes on production |

Tasks 4 to 7 can run side by side after task 3.

Task 3 needs items 1, 2, 3 and 6 of section 6.2. Items 4 and 5 are needed before anyone else is given the address.

Per `AGENTS.md`, open one design-decision issue for D1 to D6 once they are answered, and record the outcome in the wiki's Decisions.
