# Admin surface: separate subdomain, own login, own static bundle

Date: 2026-08-18
Status: approved, not yet implemented (see `sdd/issue-84-admin-subdomain-brief.md` for the ready-to-dispatch implementation brief)
Supersedes: the admin-page architecture shipped in commit `bc5cb03` (issue #84) — CORS + cross-port fetch + shared SPA bundle. That code will be removed as part of this change, not extended.

## Why this changed

Issue #84 shipped an admin page reachable from the same SPA bundle as the player dashboard, calling a separate `ADMIN_PORT` listener cross-origin (CORS + a `GET /api/admin-port` discovery endpoint, since the SPA can't know the operator's configured admin port at build time).

Two problems surfaced before it could be live-tested:

1. **Mixed-content blocking.** The admin base URL is computed client-side as `${window.location.protocol}//${window.location.hostname}:${port}`. In a real deployment (page loaded over `https://`), that becomes an `https://` fetch straight at the admin listener — which has no TLS at all (by design; TLS terminates at an external reverse proxy). Browsers block a plain `http://` fallback fetch from an `https://` page, and the admin listener can't serve `https://` directly. There is no client-side fix for this — the browser genuinely cannot reach the admin port at all once the main site is served over real TLS.
2. **Wrong security shape.** The repo owner's actual goal for the admin surface (see #14's original design, "left unexposed entirely on a self-hosted instance") is stronger than "a different port": the admin page should be **completely unreachable** for anyone who hasn't specifically configured DNS/reverse-proxy for it — independent of whether the player-facing site is public. A different port on the *same* hostname doesn't achieve that as cleanly as a genuinely separate hostname does, since the admin listener is still discoverable/reachable at `<same-host>:<admin-port>` by anyone who can reach the host at all.

## The design

The admin surface moves to its **own hostname** (a subdomain of the operator's choosing, e.g. `vault-admin.example.com` for this deployment — sibling to the player-facing `vault.example.com`, not a parent/child of it). An operator who wants the admin surface fully private simply never sets up DNS or a reverse-proxy rule for that hostname at all; nothing else needs to change. This is the same "separate HTTP surface... can be left unexposed entirely" property #14 originally specified, now extended from "separate port" to "separate origin."

### The admin listener becomes self-sufficient

`ADMIN_PORT` now serves **both** the `/admin/*` JSON API (unchanged) **and** the admin SPA's own static build — the same `go:embed` + static-handler pattern the player router already uses for its own SPA (`api.NewStaticHandler(web.FS)`), just a second, separate embedded filesystem for a second, separate build output.

Once the admin listener serves its own page, every admin API call from that page is **same-origin** — whichever hostname's reverse proxy fronts `ADMIN_PORT` is the same hostname the JS is running on. This eliminates the cross-origin problem entirely:

- **No CORS needed.** `admincors.go` and its tests get removed, not kept as defense-in-depth — it's solving a problem that no longer exists once nothing is cross-origin, and less security-relevant code is less code to get wrong.
- **No port-discovery needed.** `adminport.go` (`GET /api/admin-port`) and its tests get removed. The admin frontend goes back to plain relative-path fetches (`fetch("/admin/economy-config", { credentials: "include" })`), the same shape `api.ts` already uses for the player API.

### The cookie problem, and why the admin surface needs its own login

`vault-admin.example.com` and `vault.example.com` are **sibling** hostnames under the same registrable domain, not a parent/subdomain relationship. A cookie set without an explicit `Domain=` attribute (which is how `main.go` configures the session cookie today) is scoped to the *exact* host that set it — it is never sent to a sibling hostname, no matter how the two are related in DNS. (This is different from SameSite's "site" concept, which does ignore *port* — but it does not ignore *hostname*.)

Today's admin auth works only because both listeners share one hostname (`vault.example.com`), differing just by port — the browser happily sends the same host-scoped cookie to both. Once the admin surface is a different hostname, that stops working: a player logged into the main dashboard is not recognized as logged in on the admin subdomain at all.

**Fix: the admin surface gets its own, independent Discord OAuth login flow** — its own `/auth/discord/login` and `/auth/discord/callback` routes on the admin router, producing its own session cookie scoped to the admin hostname, checked by the existing `RequireSession` + `RequireAdmin` exactly as today. This is not extra complexity bolted onto an otherwise-simple router — it's the natural consequence of the admin surface genuinely being a separate origin, and it's arguably *more* correct than the shared-cookie approach it replaces: nothing about admin auth leaks into or depends on the player-facing session at all anymore.

**Discord OAuth requires pre-registering every valid redirect URI.** The operator will need to add `https://vault-admin.example.com/auth/discord/callback` (or their own admin hostname's equivalent) as an additional redirect URI on their existing Discord OAuth app, in Discord's developer portal — a one-time manual step, same application/client ID, just a second registered callback. This needs to be documented for self-hosters, not just done for this one deployment.

### New configuration

- **`ADMIN_BASE_URL`** (new env var, mirrors `BASE_URL`'s shape) — the admin surface's own public origin (e.g. `https://vault-admin.example.com`), used to build the admin OAuth redirect URI the same way `BASE_URL` builds the player one today (`vault/internal/auth/discord.go`, `NewDiscordOAuthConfig`).
- Deployment docs (wherever self-hosting setup lives — check `RELEASING.md` and any existing deployment docs) need a note: set `ADMIN_BASE_URL`, register its `/auth/discord/callback` as a second Discord redirect URI, and point a reverse proxy at it if you want the admin surface reachable at all — omit all three and the admin surface stays completely unreachable from outside `localhost`.

### Frontend build

The admin SPA becomes a genuinely separate build output from the player dashboard — not gated behind a client-side "which view am I" check inside the same bundle, since that would still ship admin code (however inert) to every player. `dashboard/vite.config.ts` currently builds a single `index.html` entry; add a second HTML entry point (Vite's multi-page-app support, `build.rollupOptions.input`) for an admin-only entry (e.g. `admin.html` mounting a minimal root that renders only `<AdminView />`, no nav, no player views) rather than standing up an entirely separate Vite project for one page — this is a config addition to the existing project, not a new toolchain.

`App.tsx`'s current `"admin"` view/nav button (added by #84) gets removed from the player-facing bundle entirely — the two experiences are now genuinely separate pages on separate origins, not tabs of one page.

### What ships where (embedding)

`vault/web/` currently `go:embed`s one build output for the player router's `NewStaticHandler`. This needs a second embedded tree for the admin build's output, mounted by `NewAdminRouter` the same way the player router mounts its own.

## What this does *not* change

- The already-Confirmed #14 design decision itself (single binary, two listeners sharing the DB/session store infrastructure, Discord-ID allowlist via `RequireAdmin`) — this only changes *how the browser reaches the admin listener and authenticates to it*, not the underlying auth-gate mechanism or the single-binary-two-listeners process model.
- `economy_config`/`shop_listings`/`game_item_mappings` schemas or the existing `/admin/*` handlers' business logic — untouched.
- `docker-compose.yml`'s port publishing (#71's separate scope).
