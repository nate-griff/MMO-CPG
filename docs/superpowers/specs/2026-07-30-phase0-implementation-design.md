# Phase 0 — Implementation Design

Design spec for the [Roadmap](https://github.com/nate-griff/MMO-CPG/wiki/Roadmap) Phase 0 build-out. Resolved [Decisions](https://github.com/nate-griff/MMO-CPG/wiki/Decisions) #9 (vault backend language) and turns [Architecture](https://github.com/nate-griff/MMO-CPG/wiki/Architecture) into a concrete plan for the repo scaffold, vault service skeleton, `CanonicalItem`/`ImportRule` schemas, and the minimal web dashboard.

## Stack

- **Vault service:** Go. Compiles to a single static binary, which is the best fit for "self-hostable, no manual steps beyond one `.env`" from Architecture §5.
- **Dashboard:** Vite + React + TypeScript, built to static files and embedded into the Go binary via `go:embed`. No separate Node runtime in production — one binary serves both the JSON API and the built frontend.
- **Database:** SQLite, accessed through hand-written SQL (`sqlc` generates typed Go from it) with `goose` migrations that run automatically on startup. No ORM.
- **Router:** `chi`.
- **Sessions:** `alexedwards/scs`, SQLite-backed store — signed server-side session cookies, not JWT.
- **OAuth:** `golang.org/x/oauth2` configured against Discord's endpoints directly; no separate Discord SDK.

This keeps the self-hosting story from Architecture §5 intact: `docker-compose up`, one container, one `.env`, one SQLite file on a volume.

## Repo layout (monorepo)

```
/vault/                  Go module — the vault service
  cmd/vault/main.go
  internal/
    auth/                Discord OAuth + scs session middleware
    db/                  sqlc-generated code
    api/                 HTTP handlers (chi router)
    models/              CanonicalItem, ImportRule, CheckoutSession
  db/
    schema.sql           goose migrations
    queries.sql          sqlc query definitions
  web/                   go:embed target — dashboard's build output lands here
  go.mod / go.sum

/dashboard/               Vite + React + TypeScript SPA
  src/
  package.json
  vite.config.ts

docker-compose.yml         single service: builds /vault, which embeds /dashboard's build
.env.example
```

Future game adapters (Phase 1+) get their own top-level directory (e.g. `/adapters/minecraft`) alongside `/vault` and `/dashboard`, keeping the whole project in this one repo rather than splitting into per-component repos.

## Discord OAuth flow

`.env` holds `DISCORD_CLIENT_ID`, `DISCORD_CLIENT_SECRET`, `BASE_URL`. Flow:

1. `GET /auth/discord/login` redirects to Discord's OAuth consent screen.
2. `GET /auth/discord/callback` exchanges the code for a token, fetches the Discord user profile, upserts a `Player` row keyed by Discord user ID, starts an scs session.
3. `POST /auth/logout` destroys the session.

## Data model

`CanonicalItem`, `ImportRule`, and `CheckoutSession` from Architecture §3 become SQLite tables via a goose migration in `/vault/db/schema.sql`, with `sqlc` generating typed Go accessors from queries in `/vault/db/queries.sql`. All three get schema + Go types in Phase 0 (per issue #2); only `CanonicalItem`'s read path gets an actual endpoint. `ImportRule` and `CheckoutSession` are schema-only until Phase 1's checkout flow needs them.

## API surface (Phase 0 slice)

Per Architecture §6, only what's needed for "log in, see an empty vault":

```
GET  /auth/discord/login
GET  /auth/discord/callback
POST /auth/logout
GET  /api/players/me
GET  /api/players/me/items      # empty array for now
```

## CI

`.github/workflows/ci.yml`, run on every PR: `go build ./...`, `go vet ./...`, `go test ./...`, `npm run build` in `/dashboard`. Build-passes-only for now — no lint/style enforcement, since [AGENTS.md](https://github.com/nate-griff/MMO-CPG/blob/main/AGENTS.md) already notes no coding-standards doc exists yet at Phase 0.

## Issue mapping

- **#4** (design decision: vault backend language) — closed, resolved by this spec. See [Decisions](https://github.com/nate-griff/MMO-CPG/wiki/Decisions) #9.
- **#1** (vault service skeleton) — repo scaffold, chi + scs + sqlc/goose wiring, Discord OAuth, docker-compose, `go:embed`.
- **#2** (CanonicalItem/ImportRule schemas) — `schema.sql` + `queries.sql` + generated types, done alongside #1 since they share the migration setup.
- **#3** (minimal web dashboard) — Vite/React scaffold, login button, empty items view calling `GET /api/players/me/items`.
- **New issue** (`type:chore`, `area:infra`): repo scaffold + CI specifically — the go.mod/monorepo layout and GitHub Actions workflow aren't covered by any of the three existing issues above and shouldn't be silently folded into #1 unlabeled.

**Done when** (per Roadmap): you can log in with Discord and see an empty vault, self-hosted from a fresh clone with no manual steps beyond filling in one `.env`.

## Note on location

This spec was originally drafted as a nested wiki page (`Development-Documentation/Specs/...`) to keep per-phase planning docs off the main wiki sidebar. GitHub wikis don't support multi-level page paths reliably — a second directory segment in the page path breaks link resolution ("Could not find version ..."). Implementation-design specs live here instead, under `docs/superpowers/specs/`, distinct from the wiki's canonical Vision/Architecture/Roadmap/Decisions/Games pages which describe the product itself rather than how a given phase gets built.
