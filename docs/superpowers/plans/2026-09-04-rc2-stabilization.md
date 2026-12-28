# rc.1 → rc.2 Stabilization — Implementation Plan

> **For agentic workers:** Use superpowers:subagent-driven-development to execute this plan task-by-task.

**Goal:** Fix every Blocking and Should-fix finding from the rc.1→rc.2 delta review (PR [#19](https://github.com/nate-griff/MMO-CPG/pull/19) comment [5361014127](https://github.com/nate-griff/MMO-CPG/pull/19#issuecomment-5361014127)), work through the already-filed worth-tracking follow-ups (#102-115) opportunistically, land the economy/catalog expansion (#95/#96), then cut `v0.1.2-rc.2`.

**Source of truth:** the review comment above is the authority for every Blocking/Should-fix finding — this plan organizes and batches it, it does not restate it in full; each task quotes the relevant finding verbatim so an implementer never needs the whole review.

**Not in scope:** #89 (deliberately deferred per the review brief), #90/#91 (blocked/needs-decision, different phase), #97-101 (final-release-after-rc.2 wave, not this pass), #104 and #112 (real gaps but genuinely bigger scope — an idempotency-key rework and admin optimistic-concurrency respectively — leave these issues open with an explanatory comment rather than attempting a design-shaping change here per AGENTS.md's "schema/flow changes go through an issue first" rule).

## Global Constraints

- Go module: `vault/`, module path `github.com/nate-griff/MMO-CPG/vault`. Every DB write touching more than one table runs inside `h.DB.BeginTx` / `txQueries := h.Queries.WithTx(tx)` / `defer tx.Rollback()` / `tx.Commit()`, matching `wallet.go`'s `PurchaseSlots`. New/changed sqlc queries: hand-edit `vault/db/queries.sql`, then `sqlc generate` from `vault/` (never hand-edit the three generated files in `internal/db/`).
- JSON responses go through `writeJSON` (`internal/api/players.go`). Errors go through `http.Error(w, "<lowercase message>", <status>)`.
- Go testing is TDD: write/extend the failing test first, confirm it fails, implement, confirm it passes, `go test ./...` for the whole module before considering a task done (not just the new test — this codebase's own history shows regressions hiding in unrelated packages).
- Mod (`adapters/minecraft/`) is Java 25, Gradle via `./gradlew`. `./gradlew build` runs `compileJava`, `test` (JUnit 5), and `check`. There is no live Minecraft client in this environment — every mod-side fix needs a regression test proving the specific defect via JUnit (temp-dir-backed files, mocked network client, etc., matching the existing test style in e.g. `PendingReconcileTrackerTest.java`/`ShopTabTest.java`), not a manual play-test. Say so explicitly in the task report if a fix's real-world behavior can't be fully proven this way.
- Dashboard (`dashboard/`): React 19/TypeScript/Vite/Vitest, no new npm dependencies, `fetch(..., { credentials: "include" })` pattern, `npm test` and `npm run build` both clean.
- Commit directly to this branch (long-running phase branch backing PR #19, per AGENTS.md — no per-task PR). Commit message: `fix: <description>` for Should-fix/Worth-tracking items with no issue number, `Fix #NN: <description>` for items that close a filed GitHub issue (matches this branch's existing history). One task = one or more commits, but don't mix unrelated fixes into one commit.
- No `--no-verify`, no skipped hooks.

---

## Task 1: Mod anti-duplication chain — B1, B3, B4, B5, Should-fix #5

**Files:** `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/PendingReconcileTracker.java` (+ its test), `CheckoutTab.java` (+ its test), `ImportTab.java` (+ its test), `ShopTab.java` (read-only reference — this is the pattern to mirror for B3).

This is the single highest-stakes task in this plan: four independently-confirmed live item-duplication bugs, all in the mod's claim/reconcile/import state machine, with a documented interaction (fixing B1 without B5 in the same pass makes B5 go live). Fix all four plus the related silent-failure logging gap together — they're the same review lane, the same small set of files, and splitting them risks exactly the kind of cross-fix interaction this review exists to catch.

### B1 — `PendingReconcileTracker` can never load its own file; issue #88's fix is inert

Location: `PendingReconcileTracker.java:178`, `:276`, `:412`, `:437`.

Static initialisers run in textual order (JLS 12.4.2). `INSTANCE` is declared at `:178`; `MAX_ENTRY_AGE` at `:276`. So `INSTANCE`'s constructor → `loadFromDisk()` → `:412` `MAX_ENTRY_AGE.toMillis()` executes while `MAX_ENTRY_AGE` is still `null` → NPE → swallowed whole by the bare `catch (Exception)` at `:437`. `STORAGE_FILE_NAME` (`:257`) is unaffected because a `static final String` with a constant initialiser is a compile-time constant and gets inlined; `Duration.ofMinutes(30)` is a method call and is not. **The write path works and the file is created/updated normally — only the read is dead.** `INSTANCE` is the sole accessor in production: all 10 call sites across `CheckoutTab` and `CheckoutSessionKeeper` go through it.

Why CI is green today: every disk test constructs `new PendingReconcileTracker(tempDir)` *after* class init (`MAX_ENTRY_AGE` already populated). `INSTANCE` is the only instance built during static init, and in a headless test JVM `resolveRealStorageDir()` returns `null`, so `loadFromDisk` early-returns at `:402` before touching `MAX_ENTRY_AGE`. Reachable only in a launched game.

Failure scenario: Claim → `markClaimInFlight` persists → `/give`s land → Alt+F4 → relaunch → file exists so `loadFromDisk` gets past `:402` → parses → NPEs at `:412` → swallowed → both maps empty → `addClaimButton` (`:1063`, `:1067`) sees nothing → enabled Claim button → second round of `/give` → duplication. That is issue #88 verbatim, still live.

**Fix:** move `MAX_ENTRY_AGE` above `INSTANCE` in the source (or make `INSTANCE` a lazy holder so it can't run before every static field it depends on is initialized — pick whichever is the smaller, clearer diff once you've read the actual current field layout). **Add a regression test that round-trips `INSTANCE` through a real temp-dir-backed file** — the existing disk tests all construct `new PendingReconcileTracker(tempDir)` directly, bypassing static init entirely, which is exactly why this shipped broken; the new test must exercise the same static-init path production does.

### B3 — `ImportTab`'s in-flight guard is instance-scoped where `ShopTab`'s is static; screen reopen mid-import double-mints

Location: `ImportTab.java:223` vs `ShopTab.java:752`, `:796`, `:807`.

`ImportTab.importRunInFlight` is a plain instance `boolean`. `ShopTab`'s equivalents (`inFlight`, `inventorySellInFlight`, `currentInventorySellButton`) are all `static`, and `ShopTab:175-195`'s own comment says why: *"the `ShopTab` instance itself does not survive a screen close and reopen."* `ImportTab`'s "Send Selected" flow is structurally identical but never got the same fix. A fresh `VaultScreen` (and so a fresh `ImportTab`, `importRunInFlight = false`) is constructed on every keybind press and every `/vault`.

Failure scenario: player clicks "Send Selected." The first stack's removal enters `confirmSlotState`'s read-back polling (up to ~1.75s over 3 attempts). Before it lands, player presses Esc and reopens with `V` — new `ImportTab`, guard clear, fresh scan still shows the stack (removal hasn't visibly landed on the client copy yet). Player clicks "Send Selected" again → a second independent `removeAndConfirm` for the same slot. The removal command is idempotent, so both chains' read-backs see the slot empty, both report confirmed, both call `client.importItems(...)` with the same item. No server-side idempotency key → both mints succeed → credited twice for one physical item.

Corroborating: `ShopTabTest.java:291-313` and `:1128-1154` construct a *second* `ShopTab` to simulate close-and-reopen; `ImportTabTest.java`'s equivalents (~`:744-828`) only call `layout()` twice on the same instance — the gap was never exercised.

**Fix:** mirror `ShopTab` exactly — make the tracking `static` (per-slot if practical, to avoid over-blocking unrelated items — check how `ShopTab` scopes its own static guards and match that granularity), route the completion's button re-enable through a static "current button" reference the way `ShopTab.currentInventorySellButton` does. Add a test that constructs a second `ImportTab` mid-flight (mirroring `ShopTabTest`'s close-and-reopen tests) and asserts the second instance's guard blocks a duplicate send.

### B4 — `finishClaim` reads the live `sessionDetail` instead of the `sessionId` captured at dispatch

Location: `CheckoutTab.java:2169`, `:2183-2189`, `:2628-2630`, `dispatchClaim` at `:1990`.

`dispatchClaim` captures `sessionId` at `:1990` precisely so bookkeeping survives `sessionDetail` changing, and `finishClaim`'s javadoc (`:2079-2094`) claims that's what it does — but only `clearClaimInFlight` (`:2205`) actually uses the captured id. The two calls that *are* the guard re-read the live field: `closeSession` (`:2169` → `sessionDetail.id()` at `:2632`, early `return false` at `:2628-2630` when null) and `recordFailure`/`clear` behind `if (sent > 0 && sessionDetail != null)` at `:2183`. `applyOutcome` (`:985`) nulls `sessionDetail` on any `fetchOutcome` failure, and the confirm chain spans ~1.75s, so a rebuild interleaves.

Failure scenario: vault flaky → Claim → `/give`s land → player switches tabs and back inside the window → `getActiveSession` fails → `sessionDetail = null` → `closeSession` returns `false` without attempting reconcile, `:2183`'s guard is false so no `recordFailure` either, then `clearClaimInFlight` removes the last marker → session still `Active`, tracker empty, disk empty → vault recovers → enabled Claim → duplication. No warning shown either, since `closeSession` returned before appending its warning text.

**Fix:** thread the captured `sessionId` through all of `finishClaim` — give `closeSession` a `sessionId` parameter, use it at `:2185`/`:2187`, change `:2183`'s guard to `sent > 0 && sessionId != null`. Add a test that nulls `sessionDetail` mid-claim (simulating the tab-switch-triggered refresh failure) and asserts the reconcile/failure-recording path still runs off the captured id.

### B5 — The heartbeat pins a stale in-flight session `Active` forever, defeating the 30-minute prune's premise

Location: `PendingReconcileTracker.java:259-276`, `:419`, `:431`; `CheckoutSessionKeeper.java:237-268`.

**Currently masked by B1 — goes live the moment B1 is fixed, so it must land in this same task.** The prune's javadoc justifies itself with "by 30 minutes any session this tracker still has an entry for has certainly already been swept server-side" (sweep constants `60s`/`5min`, verified correct) — but `heartbeatTick` never consults `PendingReconcileTracker`, unlike its sibling `reconcileActiveSession` which checks both states at `:405`/`:421`. While the game is linked, `heartbeatTick` refreshes `last_heartbeat_at` on whatever session is Active every 60s — including one stuck in-flight from a *previous process* — so the sweeper never fires and the session stays `Active` indefinitely.

Failure scenario: T+0 claim + Alt+F4 → T+1min relaunch, marker restored, heartbeat pins the session `Active` → player plays 30 min looking at a dead "Claim in progress…" button → T+32min ordinary quit-and-relaunch → `loadFromDisk` prunes the now-32-minute-old entry at `:431` → tracker empty, session still `Active` → enabled Claim → duplication (reconcile succeeds this time, marks Consumed).

**Fix:** skip `client.heartbeat(...)` in `heartbeatTick` when `isClaimInFlight(session.id())`. Keep heartbeating the `pendingClaimedStates != null` case so #60's retry button stays live. Correct the `MAX_ENTRY_AGE` javadoc if it overclaims. Add a test asserting `heartbeatTick` skips the network call for an in-flight session id.

### Should-fix #5 — Both halves of the tracker's persistence fail completely silently

Location: `PendingReconcileTracker.java:437-442` (read), `:493-495` (write).

Neither logs. `resolveRealStorageDir` (`:366-378`) — the class's third degradation path — gets this right (logs a `warn` naming #88); these two don't. **B1 is the proof this matters**: a code defect, not a corrupt file, was hidden with no log and no failing test. On the write side, e.g. an AV scanner briefly holding the file on Windows makes `Files.move` throw `AccessDeniedException` → swallowed → `markClaimInFlight` returns as if durable → Alt+F4 → silent dupe.

**Fix:** log at `warn` with the throwable at both sites. Add bounded retry of the move on the write side. **Keep `ATOMIC_MOVE`** — do not add a non-atomic fallback; a torn file makes `loadFromDisk` fail *open*, which is the dangerous direction.

**Report:** note in the task report whether B1's fix and B5's fix landed in a way that a reviewer can confirm they're genuinely coupled (e.g. do they share a code path, or are they two independent one-line changes that merely happen to be filed together) — this matters for how carefully the task reviewer needs to check the interaction.

**Suggested model:** implementer on standard/Sonnet-tier (multi-file state-machine reasoning, four interacting fixes). Task review on the most capable available model — this is the highest-consequence task in the plan (four confirmed live duplication bugs) and deserves it; keep the reviewer's scope to exactly this diff.

---

## Task 2: Vault abandon-sweep — B2, Should-fix #1

**Files:** `vault/internal/reconcile/abandon.go`, `vault/db/queries.sql` (the sweep query), `vault/cmd/vault/main.go` (sweeper startup — `StartAbandonSweeper` call site), tests in `vault/internal/reconcile/abandon_test.go`.

### B2 — A dashboard checkout with the game not running permanently Locks the items after 5 minutes

Location: `vault/cmd/vault/main.go:296`, `vault/db/queries.sql:238-242`, `vault/internal/reconcile/abandon.go:135-151`, `dashboard/src/api.ts`.

The sweep predicate is `started_at < cutoff AND (last_heartbeat_at IS NULL OR last_heartbeat_at < cutoff)` with `cutoff = now - 5min`. The only thing in the system that ever writes `last_heartbeat_at` is the mod's `CheckoutSessionKeeper`, and `heartbeatTick` returns immediately unless linked. **The dashboard — where checkout sessions are actually created — never heartbeats at all** (confirmed: no occurrence of `heartbeat` anywhere in `dashboard/src/`).

Failure scenario: player checks out an item from the dashboard (phone, work laptop, before launching the game). Minecraft isn't running, nothing heartbeats. At T+5min the session flips `Abandoned` and every item flips `CheckedOut → Locked` (`MarkCanonicalItemLocked` is a CAS to `Locked`, never back to `Stored`). Player launches Minecraft, clicks Claim: `Reconcile` 404s, items are `Locked` — excluded from every `vault_state = 'Stored'` lookup. Phase 1 ships no admin unlock tooling; recovery requires direct DB surgery.

**Fix:** split the predicate by whether a heartbeat ever arrived — keep the 5-minute `last_heartbeat_at < cutoff` branch as-is, give the `last_heartbeat_at IS NULL` branch a much longer `started_at` window (pick a value and justify it in a code comment — this is a judgment call the review left open; something on the order of the same timescale a person might reasonably take between checkout and launching the game, e.g. an hour, is defensible — don't agonize over the exact number, the point is "much longer than 5 minutes," not a precisely-tuned constant). A never-heartbeated session provably never handed anything to a player, so that branch can also safely return items to `Stored` rather than `Locked` — do that too, it's explicitly called out as "the minimum viable change for rc.2 even if the timing is left alone."

### Should-fix #1 — Abandon sweeper mass-Locks every live session after a vault outage >~4 min

Location: `vault/internal/reconcile/abandon.go:161-181`.

Plain ticker, no startup grace; first tick fires 60s after restart with `cutoff = now - 5min`. The sweeper cannot distinguish "the client died" from "the vault was unreachable" — the evidence is identical. Ten players mid-session, a 4-minute deploy, and all ten get Locked before their next heartbeat can prove they were alive.

**Fix:** `cutoff := max(now - timeout, processStartedAt)` — a session that started heartbeating before this process existed can't be judged abandoned by a clock that only just started ticking.

**Report:** since both fixes touch the same predicate/function, note in the report whether you implemented them as one combined change to the cutoff logic or two separate changes, and why.

**Suggested model:** standard/Sonnet-tier (concurrency-adjacent, but a single well-scoped Go function). Task review: standard-tier is fine given the file is small and the fix is well-specified, but confirm the reviewer actually runs (or reads test evidence for) the sweeper's existing test suite, not just eyeballs the diff — `abandon_test.go` has real timing-sensitive tests.

---

## Task 3: Vault transaction and session-state correctness — Should-fix #2, #3, #4

**Files:** `vault/internal/api/sessions.go`, `vault/internal/api/router_test.go`, `vault/internal/reconcile/abandon_test.go`, `vault/db/queries.sql` / `vault/cmd/vault/main.go` (wherever the DSN/connection setup lives).

### Should-fix #2 — `Create`'s conflict-recovery retry loop holds SQLite's write lock across up to 500ms of `time.Sleep`

Location: `api/sessions.go:129-134`, `:270-296`.

Under `_txlock=immediate` the lock is taken at `BeginTx`, and the loop is entered without rolling back first (`defer tx.Rollback()` only fires on return). `db_pool_test.go:282-359` proves the consequence: unrelated writes block for the duration, including `TouchAdapterToken` on every adapter-authenticated request.

**Fix:** `_ = tx.Rollback()` before entering the retry loop — the loop reads via `h.Queries` (autocommit), not the open transaction, so it needs no open transaction while it sleeps/retries.

### Should-fix #3 — The main API test harness no longer mirrors production's DB config, and its comment claims it does

Location: `api/router_test.go:26`, `:31-41`; `reconcile/abandon_test.go:19-31`.

Opens with no DSN pragmas while claiming to "mirror `cmd/vault/main.go`'s connection setup, including `SetMaxOpenConns(1)`." The load-bearing gap is `foreign_keys`, which SQLite defaults to OFF: `adapter_tokens.player_id`, `canonical_items.owner_id`, and `checkout_sessions.player_id` are all `REFERENCES players(id)`, so a handler writing an unresolvable id passes CI and 500s only in production. **This is exactly the green-CI/broken-live gap that let #73 and #88 through** — fixing it is higher-value than its "should-fix" label suggests.

**Fix:** add the same DSN pragmas `cmd/vault/main.go` uses (at minimum `foreign_keys=on`) to the test harness's connection setup in both files, and update the stale comment to match what's actually now mirrored. After the fix, run the full suite and fix any test that was silently relying on FK enforcement being off (there may be none, but check).

### Should-fix #4 — Reconcile collapses "already reconciled", "swept to Abandoned", and "no such session" into one opaque 404

Location: `api/sessions.go:558-569`, `:689-697`.

Three server states demanding three different client behaviours. Worse than at rc.1 *because* #88's tracker now persists: a retry loop that can never recognise success is permanent rather than dying with the JVM. Scenario: reconcile commits at t≈9.9s, both the 10s server write timeout and the mod's 10s request timeout fire, the response is lost, and "Retry closing session" 404s forever with an unclearable warning — for an operation that actually succeeded.

**Fix:** map `Reconciled` → 200 (idempotent replay: the session already reflects this reconcile's outcome, tell the caller it succeeded rather than erroring), `Abandoned` → 409 with a distinct body (the caller needs to know this is unrecoverable via retry, not transient), keep 404 only for a genuinely nonexistent session id. This is a small, well-defined state-to-status mapping — write it as an explicit switch, not nested conditionals.

**Note for Task-dispatching controller:** issues #106 (mod's `retryReconcile` treats a permanent 404 as transient) and #107 (missing malformed-file test) depend on this task's #4 fix landing first — dispatch them after this task completes, not before.

**Suggested model:** standard/Sonnet-tier (three separate, well-specified fixes in one file, moderate DB/transaction judgment).

---

## Task 4: Shop economy correctness — Should-fix #6, #7, #8

**Files:** `vault/internal/migrations/sql/00003_phase1_minecraft.sql` (or a new migration if this project's convention has moved to append-only by the time you read this — check whether 00003 has already shipped in a real release tag; if `v0.1.2` final hasn't been tagged yet, editing 00003 directly is fine and matches how `#96`'s economy work is being handled in this same plan's Task 7), `vault/internal/api/adminshop.go`, `vault/internal/api/shop.go`, their tests.

### Should-fix #6 — No non-negativity guard on shop prices anywhere

Location: `00003_phase1_minecraft.sql:41` (only enforces `CHECK (buy_price > sell_price)`, which both-negative satisfies), `adminshop.go:42-56` (validates only the relative comparison), `SafeMultiply` (sign-blind by design).

A listing with `sell_price=-1000000, buy_price=-999999` passes every check, making `Sell` debit on a sale and `Buy` credit on a purchase, with the balance pre-check neutered. Same shape as #87, on the sign axis instead of magnitude.

**Fix:** `CHECK (sell_price >= 0)` / `CHECK (buy_price >= 0)` in the migration, plus the matching validation in `adminshop.go` so a bad admin PUT fails at the API layer with a clear message rather than relying solely on the DB constraint to reject it.

### Should-fix #7 — `Buy`/`Sell` fold real DB errors from the listing lookup into a blanket 400; `SellDirect` differentiates correctly

Location: `shop.go:116-120`, `:345-349` vs `:251-266`.

A genuine internal DB failure misreports as a client error. The delta's stated goal was making all three consistent; on this axis they aren't.

**Fix:** adopt `SellDirect`'s `errors.Is(err, sql.ErrNoRows)` split in `Buy` and `Sell`.

### Should-fix #8 — `Sell`'s overflow check runs after mutating rows; `Buy`/`SellDirect` check before any write

Location: `shop.go:135-157` then `:164-168`, vs `:356-360` and `:272-276`.

Not a live bug today — one `BEGIN IMMEDIATE` transaction with deferred rollback, and directly tested — but a real asymmetry that becomes a bug if `Sell`'s transaction is ever split.

**Fix:** reorder `Sell` to check-then-mutate, matching `Buy`/`SellDirect`'s structure.

**Suggested model:** standard/Sonnet-tier for #7 and #8 (money-correctness, deserves care even though mechanical); #6's migration+validation pairing can go to the same implementer in the same task rather than splitting further.

---

## Task 5: Stale comments — Should-fix #9, #10

**Files:** `vault/internal/api/itemsimport.go:103-105`, `vault/internal/api/adapterlink.go:121-123` (and the parallel comment on the `Confirmed` branch).

### Should-fix #9

`itemsimport.go:103-105` still claims "The DB connection pool is `SetMaxOpenConns(1)`, so holding this transaction open genuinely blocks other goroutines' queries" — commit `a4176d8` set `maxOpenConns = 10` (`main.go:60`). The check itself is still correct, just for a different reason now (`BEGIN IMMEDIATE`). `main.go`'s own comments were updated (`:45`, `:154`, `:196`) and `shop.go:79-83` states it correctly — `itemsimport.go` is the one site missed.

**Fix:** update the comment to state the real current reason (`BEGIN IMMEDIATE` serializes this, not the pool size).

### Should-fix #10

`adapterlink.go:121-123` claims no device-link reaper exists — this delta added one (`internal/reconcile/devicelink.go`). The double-check in `Poll` is still genuinely necessary (closes the up-to-60s gap before the sweeper reaps), but the stated reason is now false and invites a future reader to delete it as dead code.

**Fix:** update the comment to describe the real remaining reason for the double-check.

**Suggested model:** cheapest/Haiku tier — pure comment corrections, zero logic change, trivial to verify (`go build` + re-read).

---

## Task 6: Dashboard admin UX — Should-fix #12, #13

**Files:** `dashboard/src/views/admin/ItemCatalogPanel.tsx`, `ShopListingsPanel.tsx`, `dashboard/src/adminApi.ts`, `dashboard/vite.config.ts`, `Dockerfile`, `.github/workflows/ci*.yml` (whichever workflow file runs the dashboard build split).

### Should-fix #12 — Admin "Remove" is destructive with no confirmation, backed by a full-replace PUT

Location: `ItemCatalogPanel.tsx:40-42`, `:140-142`; `ShopListingsPanel.tsx:27-29`, `:100-103`; `adminApi.ts:100-109`, `:117-126`.

Misclick Remove, don't notice, click Save to persist an unrelated edit, and the mapping is gone server-side with no undo.

**Fix:** add a confirmation step (a native `confirm()` is acceptable given this codebase's existing minimal-dependency style — check whether the admin panels already have a confirmation pattern elsewhere before inventing a new one) before a Remove action takes effect in either panel.

### Should-fix #13 — `vite.config.ts`'s "separate artifact" comment overclaims

Location: `vite.config.ts:10-18` vs `Dockerfile:13-31` and the CI workflow's dashboard build steps.

The module-graph half is true (no player→admin imports). But `vite build` emits both entries into the same `dist/` — the actual separation guarantee comes from `rm -f` steps hand-duplicated in the Dockerfile and CI. Not a hole in the shipped image, but a future deploy path copying raw `dist/` would leak `admin.html` to the player origin.

**Fix:** correct the comment to describe the real guarantee (build-time module isolation + a post-build filter step, not artifact isolation from `vite build` alone), and consolidate the `rm -f` filter logic that's currently hand-duplicated between the Dockerfile and CI into one script both call (a small shell script under e.g. `scripts/` or similar — match whatever the repo's existing convention is for small build-support scripts; if there is none, a short inline comment explaining they must be kept in sync is an acceptable fallback if a shared script turns out to be awkward for this specific Dockerfile-vs-CI split — use judgment, this is a minor consistency improvement, not worth a large refactor).

**Suggested model:** standard/Sonnet-tier (touches build tooling across three files plus a UI confirmation flow).

---

## Task 7: Economy and catalog expansion (#95, #96)

**Files:** `vault/internal/migrations/sql/00003_phase1_minecraft.sql`, `vault/db/queries.sql` (only if new query shapes are needed — check first, the existing `ReplaceGameItemMappings`/`ReplaceShopListings`-style queries likely already cover bulk insert), `vault/internal/migrations/migrations_test.go`, `docs/economy/initial-economy-table.csv` (already committed, read-only input).

**Context:** the project owner already did the tuning work #95 calls for — `docs/economy/initial-economy-table.csv` (164 rows: `item_name, original_price, multiplier_price, sell_price, buy_price`, sourced from a public Minecraft item-value spreadsheet, slimmed and re-tuned) is the settled pricing data. Validated already: no duplicate item names, every row has `buy_price > sell_price > 0`. All 164 items are non-equipment (blocks, food, mob drops, ores/ingots, rare items — no swords/tools/armor, which already have their own material-tier ladder in the existing seed). **This task is the code change (#96's scope: hardcode as shipped defaults), not the tuning judgment call (#95) — that part is done.**

**Decision already made (ruling, not open for re-litigation):** implement as updated migration seed data (the simpler of the two options #95 offered), not a new bulk import/export admin feature — the latter is meaningful new feature scope beyond what's needed to ship the tuned defaults, and can be proposed separately later if still wanted.

### Steps

1. **Map every item name to a real `minecraft:` namespaced item ID.** The CSV's names are concatenated lowercase (`rottenflesh`, `witherskeletonskull`, `enchantedgoldenapple`) and need converting to actual Minecraft item IDs (`minecraft:rotten_flesh`, `minecraft:wither_skeleton_skull`, `minecraft:enchanted_golden_apple`). Do this carefully — get every one right rather than guessing at snake-casing; cross-check against known Minecraft Java Edition item ID conventions. Flag in the report any name you're not confident maps to a real, current item ID rather than silently guessing.

2. **Assign `category` and `subcategory` per item**, matching the existing seed's established convention exactly: **use `'Material'` for every new item** (the existing seed already puts `oak_log` under `Material` rather than `BuildingBlock` — only `Cobblestone` is `BuildingBlock`, and introducing a new "building block" bucket for some of the new items would create an inconsistent taxonomy against that precedent; consistency with existing rows matters more here than a theoretically-cleaner split). `subcategory` is PascalCase, one word or concatenated words matching the existing style (`CopperIngot`, `LapisLazuli`, `WitherSkeletonSkull`), and must be unique per `(game_id, category, subcategory, material)` — since `material` will be NULL/empty for all of these (matching how `Coal`, `Diamond`, etc. already have no `material` value), `subcategory` alone is the effective key here, so make sure no new subcategory collides with an existing one or with another new one.

3. **Derive `base_tier` (1-10) from the CSV's price data**, not by hand-classifying 164 items' rarity individually. Fit a monotonic mapping from `sell_price` to a 1-10 tier, calibrated against the existing 11-item examples already in the seed (`Cobblestone`=1 sell=1, `OakLog`=1 sell=2, `Coal`=2 sell=3, `CopperIngot`=2 sell=4, `Redstone`=3 sell=4, `LapisLazuli`=3 sell=5, `IronIngot`=3 sell=6, `GoldIngot`=3 sell=8, `Emerald`=5 sell=15, `Diamond`=6 sell=25, `NetheriteScrap`=8 sell=60) — a log-scale bucketing is the natural fit given the existing examples span sell prices 1→60 across tiers 1→8. Clamp to `[1, 10]`. Document the exact formula you used in a SQL comment above the new INSERT block so a future admin can see the rule, not just the resulting numbers (matching this migration's existing comment style, e.g. the "Tools + weapons: base_tier follows Minecraft's real tech ladder" comment already there).

4. **Write the new `game_item_mappings` and `shop_listings` INSERT statements** into `00003_phase1_minecraft.sql`, appended after the existing seed data (additive — don't touch the existing 11-item `shop_listings` rows or the tool/weapon/armor rows). Use the CSV's `sell_price`/`buy_price` columns directly for `shop_listings` (already validated `buy > sell > 0` for every row). Use the same `lower(hex(randomblob(16)))` id-generation pattern the existing rows use.

5. **Update the migration test** (`migrations_test.go`'s `TestMigrationsCreatePhase1Tables` or add a new test) to assert the new row counts — total `game_item_mappings` rows for `minecraft` and total `shop_listings` rows should both increase by 164 (or however many actually make it through step 1's mapping — if you drop any as unmappable, the count reflects that and the report explains why).

6. **Run `sqlc generate`** if step 4 needed any new query shapes (it likely doesn't — check `ReplaceGameItemMappings`/`ReplaceShopListings` and the admin catalog/shop handlers first), confirm no unexpected diff in the generated files.

7. **`go test ./...`** clean, including the updated migration test.

**Report:** list any of the 164 items you couldn't confidently map to a real item ID (and what you did with them — skip with a note, or best-effort with a flag), and state the exact tier-derivation formula used so the controller can sanity-check a few values by hand before this is considered done.

**Suggested model:** standard/Sonnet-tier — the item-ID mapping needs real Minecraft knowledge and careful verification across 164 rows, not mechanical transcription. Task review should specifically spot-check a sample of the ID mappings and the tier formula's output at a few points (e.g. does `netherstar` at sell=30000 land at tier 10, does `basalt` at sell=1 land at tier 1) rather than just checking the SQL is well-formed.

---

## Task 8: Worth-tracking batch A — small Go correctness (#102, #103, #108, #109)

**Files:** `vault/db/queries.sql`, `vault/internal/db/queries.sql.go` (regenerated), `vault/cmd/vault/main.go`, `vault/internal/economy/tier.go`, `vault/internal/api/admincatalog.go`, `vault/internal/api/itemsimport.go`.

Batch these four — each is a small, independent, well-specified fix in a different file, no shared state between them.

### #102 — `UpdateCheckoutSessionReconciled` is the only state transition without a compare-and-swap

`vault/db/queries.sql` — every sibling transition is a deliberate CAS with `RETURNING`, guarding against a concurrent transition already having moved the row. This one isn't. Correct today only because `_txlock=immediate` serialises it against the sweeper — i.e. resting on a DSN query-string parameter rather than the statement itself. **Fix:** add the same CAS pattern (`WHERE status = 'Active' ... RETURNING`) the sibling queries use, and update the Go call site to handle the "no rows" case the same way its siblings do.

### #103 — Both HTTP servers share one 20s shutdown deadline sequentially

`vault/cmd/vault/main.go:365-384` (approximate — confirm current line numbers) — if the player server consumes the deadline, the admin server gets an already-expired context and drops in-flight connections without draining. **Fix:** give each server its own shutdown deadline (run both shutdowns concurrently with `errgroup` or two goroutines + a `sync.WaitGroup`, each with its own `context.WithTimeout`), rather than sequential calls sharing one budget.

### #108 — `ComputeTier`'s `capRemainder` arithmetic can wrap on an unvalidated admin-supplied `baseTier`

`vault/internal/economy/tier.go:32-36` assumes a bounded `baseTier`; `admincatalog.go:60-104` never bounds-checks it. Near `math.MinInt64`, `(10 - baseTier) * 2` can wrap before the clamp runs. Admin-only input, not hostile-player-reachable, but still worth closing. **Fix:** either bounds-check `baseTier` in `admincatalog.go`'s validation (reject anything outside a sane range like `[1, 10]` at the API layer — arguably the more correct fix, since a `baseTier` outside that range is nonsensical for this game's tier system regardless of overflow) or make `ComputeTier`'s arithmetic overflow-safe directly. Prefer the input-validation fix — it addresses the actual nonsensical-input problem, not just this one arithmetic symptom of it.

### #109 — Raw unclamped enchant level persisted into `tags_json` though `ComputeTier` clamps it for scoring

`vault/internal/api/itemsimport.go:131-137` — cosmetic/stacking-equality concern (two imports of "the same" absurdly-over-enchanted item could produce different tag strings even though their scored tier is identical), not a security issue. **Fix:** clamp the enchant level the same way before persisting it into the tag string, so the stored representation matches what was actually scored.

**Suggested model:** standard/Sonnet-tier for #102 and #103 (concurrency/lifecycle correctness); cheapest/Haiku-tier is plausible for #108 and #109 individually but since all four are being batched into one dispatch anyway, run the whole batch at standard tier.

---

## Task 9: Worth-tracking batch B — request limits and admin panel tests (#110, #111, #113)

**Files:** `vault/internal/api/itemsimport.go`, `vault/internal/api/router.go` or `vault/cmd/vault/main.go` (wherever middleware is wired), `vault/internal/api/router_test.go` or `itemsimport_test.go`, `dashboard/src/views/admin/*.tsx` and their tests.

### #110 — No cap on import batch size or request body size

`itemsimport.go:46-98`; no `http.MaxBytesReader` anywhere in `router.go`/`main.go`. **Fix:** add `http.MaxBytesReader` on the import endpoint (and reasonably, on other player-writable POST endpoints if there's an easy place to apply it uniformly via middleware — check whether one already exists before adding several ad-hoc ones), plus an explicit cap on the `items` array length in `itemsimport.go` with a clear rejection message. Pick reasonable limits and state them in a comment (e.g. a body size that comfortably covers a full-inventory import with enchantment data, an item-count cap matching a full inventory's slot count) — exact numbers are a judgment call, document the reasoning.

### #111 — Admin panels have no client-side validation on numeric or id fields

`dashboard/src/views/admin/*.tsx` — add basic validation (non-empty required fields, numeric fields actually numeric and in a sane range) before a PUT is sent, with a clear inline error rather than letting the server-side validation (once #108/#6-equivalent fixes land) be the only feedback.

### #113 — Admin panel test gaps: in-flight save guard and `EconomyConfigPanel`'s empty-input-becomes-zero

Add the missing test coverage the review named: an in-flight save guard test (matching the pattern `CheckoutView`/`ShopView` already use, per Should-fix #12's neighboring context) for the admin panels that lack one, and a test asserting `EconomyConfigPanel.tsx:17-20`'s `Number("") === 0` coercion behavior — either confirm it's intentional and lock it in with a test, or fix it to reject/ignore a cleared field instead of silently submitting `0` (use judgment on which is more correct; if you fix the behavior, note that in the report since it changes behavior beyond "just add a test").

**Suggested model:** standard/Sonnet-tier.

---

## Task 10: Worth-tracking batch C — mod-side, depends on Task 3 (#106, #107)

**Files:** `adapters/minecraft/src/main/java/dev/nategriff/mmocpg/CheckoutTab.java`, `PendingReconcileTracker.java`, their tests.

**Do not dispatch this task until Task 3 (Should-fix #4, the Reconcile status-code remapping) has landed** — both fixes here depend on the vault now returning distinguishable status codes for "already reconciled" vs "genuinely gone."

### #106 — `retryReconcile` treats a permanent 404 as transient

`CheckoutTab.java:2450-2473`, `:2640-2643` — the retry button can be pressed forever with a raw `vault API error 404` in the status line, even for a session that's gone for good. Now that Task 3 makes the vault return 409 (Abandoned) distinctly from 404 (genuinely missing) and 200 (already reconciled — idempotent success), update `retryReconcile` to treat those three cases differently: 200 → show success and stop retrying; 409 → show a clear terminal message and stop retrying (nothing to retry); 404 → still potentially worth one clear "this session no longer exists" terminal state rather than an infinite retry loop.

### #107 — Nothing feeds `loadFromDisk` an unparseable file

`PendingReconcileTrackerTest.java:376-408` — this path fails **open** (the dangerous direction), and a test asserting both the empty-degrade behavior *and* a logged warning (from Task 1's Should-fix #5 fix) would have caught B1. Add that test now that both B1 and #5 are fixed.

**Suggested model:** standard/Sonnet-tier.

---

## Task 11: h2c/GOAWAY investigation (#115)

**Files:** none changed unless the investigation concludes a fix is needed — this task's primary output is a finding, posted as a comment on issue [#115](https://github.com/nate-griff/MMO-CPG/issues/115), not a code change.

**Context:** this delta enabled h2c (HTTP/2 cleartext) on both listeners plus graceful shutdown. `http.Server.Shutdown` sends GOAWAY; the mod's JDK `HttpClient` in `HTTP_2` mode (`VaultApiClient.java:143`) retries streams above GOAWAY's last-processed-stream-id on a new connection — supposed to be safe, since last-stream-id is precisely a promise those streams weren't processed. **Open question:** does Go's `x/net/http2` server guarantee a stream already dispatched to a handler is always at or below the last-stream-id in its *second* GOAWAY? If not, the JDK could silently replay a processed POST — double wallet credit for `sell-direct`, double mint for `import`, no idempotency key anywhere to catch it.

This environment now has a real HTTPS-terminated path available for testing (`https://vault.example.com`, proxying to this vault instance, confirmed negotiating real h2 via TLS+ALPN — verified earlier this session) as opposed to h2c-only localhost, if live traffic generation would help settle this empirically rather than purely by reading source.

**What settling it requires:** read `golang.org/x/net/http2`'s `startGracefulShutdown`/`goAway` implementation (vendor it locally via `go mod download` and read the actual source in the module cache, or fetch it from `pkg.go.dev`/the GitHub mirror) — specifically how the last-processed-stream-id in the *second* GOAWAY relates to streams already handed to a handler goroutine — against the JDK's `Http2Connection` retry logic (Java's own `HttpClient` source, or its documented behavior if source isn't practical to obtain here).

**Deliverable:** a comment on issue #115 stating the conclusion (safe / unsafe / genuinely inconclusive from available sources) with the specific evidence (source line references, doc citations) backing it. **If the conclusion is "unsafe," do not implement the idempotency-key fix in this task** — that's the same larger architectural change #104 already identifies as out of scope for this pass; instead, update #115's own text to make clear it's now confirmed rather than suspected, and note it should be escalated (e.g. relabeled priority or connected to #104) rather than left as an open question.

**Suggested model:** most capable available model — this requires reading and correctly reasoning about two different HTTP/2 implementations' internals, exactly the kind of task where a weaker model producing a confident-sounding wrong answer is worse than not attempting it. Keep the scope narrow: this one question, not a general h2/h2c audit.

---

## Task 12: Cut v0.1.2-rc.2

**Not a subagent task — the controller does this directly after every prior task's fixes are committed, all issues (#102, #103, #106, #107, #108, #109, #110, #111, #113, #115) are closed or updated, `go test ./...` / `npm test` / `npm run build` / `./gradlew build` are all green, and the final whole-branch review (per subagent-driven-development's process) is clean.**

Per `RELEASING.md`: `mod_version` in `adapters/minecraft/gradle.properties` stays `0.1.2` (unchanged — same version, next release candidate). Tag the commit `v0.1.2-rc.2`, push the tag (`git push origin v0.1.2-rc.2`) — this triggers `.github/workflows/release.yml`, publishing a GitHub prerelease with the mod jar and a versioned image to GHCR. After the workflow completes, verify per `RELEASING.md`'s own instructions: `gh release view v0.1.2-rc.2 --json publishedAt,assets` and confirm a fresh timestamp and asset digest, not just that the jobs went green.

Also: post a summary comment on issue #92 (the rc.1→rc.2 review) confirming every Blocking finding is fixed and every Should-fix finding is fixed-or-deferred-with-reason (per its own "Done when" checklist), then close #92, #94, #95, #96.
