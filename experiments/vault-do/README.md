# TRIAL: the vault's checkout flow on a Durable Object

Not for merging. It answers one question: should the vault move from Go and
SQLite to TypeScript on a Cloudflare Durable Object? The Go vault is untouched.

## What is ported

Eligibility, checkout, get and active session, claim, heartbeat, reconcile
(late reports too), the abandoned-session sweeper (as an alarm), mod tokens and
game-server credentials, and `GET /api/players/me/items`. The schema and seed
data are generated from the Go vault's own migrations.

Not ported: dashboard sign-in (so no checkout from the web page), shop, import,
wallet, device and server linking, admin pages, rate limiting, static pages.

## Run it self-hosted

    npm ci
    npm run build
    TRIAL_KEY=choose-something TEST_HOOKS=1 npm run selfhost   # 127.0.0.1:8787
    TRIAL_KEY=choose-something npm test                         # about a minute
    TRIAL_KEY=choose-something npm run bench
    TRIAL_KEY=k node test/selfhost-crash.mjs                    # starts its own workerd; wipes ./data

## Run it on Cloudflare (throwaway, test data only)

    npx wrangler login
    npm run deploy
    npx wrangler secret put TRIAL_KEY        # a long random value
    BASE_URL=https://<the address deploy printed> TRIAL_KEY=<it> npm test
    BASE_URL=https://<the address deploy printed> TRIAL_KEY=<it> npm run bench
    npx wrangler delete                      # when done

It creates one new Worker, `mmo-cpg-vault-trial-do`, and touches no other.
Without the key every request is a 404. `TEST_HOOKS` allows any SQL from a key
holder, so never put real data in it. Not yet run on Cloudflare.

## Results (29 Dec 2026)

The same 36 black-box tests, taken from the Go checkout tests, pass against the
Go vault and against this port on workerd. Randomised overlapping traffic found
no duplicated or lost item. Eight `kill -9`s of workerd under load lost no
acknowledged reconcile; this is a process crash, not a power cut.

GitHub's 4-core runner, load generator on the same machine, so rough:

| Players at once | Go req/s | Go p95 | Port req/s | Port p95 |
|---|---|---|---|---|
| 1 | 820 | 1-2 ms | 908 | 1-2 ms |
| 16 | 1275 | 19-41 ms | 1775 | 12-14 ms |
| 64 | 1206 | 96-154 ms | 1956 | 54-76 ms |

Durability settings were not compared, which may explain some of the gap.

Billed rows per request (read/written): checkout of 2 items 15/6, get 9/1,
claim 4/2, heartbeat 7/3, reconcile 11/4.

## What differs from Go

- Durable Object SQLite refuses `CREATE TEMP TABLE` (`SQLITE_AUTH`, seen on
  workerd). `scripts/gen-schema.mjs` rewrites migration 14.
- In Go an early `return` rolls a transaction back. In `transactionSync` it
  commits; only a `throw` rolls back. Every ported handler throws.
- The sweeper is an alarm, set only while something is checked out, so an idle
  object sleeps. It survived a restart on workerd.
- The insert-race retry loop in Go's `Create` is gone: one object runs one
  transaction at a time.
- JSON field names are case-sensitive here; Go's decoder is not.
- workerd's config schema marks on-disk Durable Object storage
  "EXPERIMENTAL; SUBJECT TO BACKWARDS-INCOMPATIBLE CHANGE". This is what a
  self-hoster would run on.
