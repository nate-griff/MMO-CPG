# Stardew Valley Adapter (v1) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Sell crops in Stardew Valley for coins, and buy crops with coins and receive them in game (singleplayer, nothing stored).

**Architecture:** The vault first learns to keep games apart, then gets Stardew rows. A game-free `Core` library holds the vault client and the sell and delivery state, so agents can build and test it without the game. A thin SMAPI `Mod` wires it to save events, inventory and menus.

**Tech Stack:** Go (chi, sqlc, goose, SQLite); React/Vite dashboard; C# (`Core` targets net6.0, tests run on net8.0 with xUnit), SMAPI 4.5.x, `Pathoschild.Stardew.ModBuildConfig`, Stardew Valley 1.6.15.

**Spec:** [2026-12-28-stardew-adapter-design.md](../specs/2026-12-28-stardew-adapter-design.md). Rules such as CON-7 are from [the adapter requirements](../specs/2026-12-28-adapter-requirements-design.md). Read both.

## Global Constraints

- `gameId` is `stardew`. Native item ids are qualified ids, such as `(O)24`.
- A failure may lose an item; it never copies one.
- A parcel turns into items only after the vault has recorded them as gone.
- Sales are sent only after the game has saved. Every retry uses the same `Idempotency-Key` and body; retry only a vault that sends `X-Request-Keys`.
- v1 sells normal-quality base crops with no `modData`, custom name or preserve data. No equipment, no storage, no multiplayer, no coin and gold exchange.
- No network call on the game thread; results are applied on the game thread in `UpdateTicked`. HTTP timeouts: 3 s connect, 10 s total.
- Game, SMAPI and MonoGame files are never committed, cached or published. `adapters/stardew/` is LGPL-3.0.
- Do not automate the real game until the store's terms have been checked. Do not push to `claude/cloud-playtest`.
- Migration numbers: take the next free one at merge time (the Phase 1.5 plan also claims `00010` onwards).

## Review Focus

1. An admin settles some items of a silent session, then the adapter reports late (with #135 the vault answers 200): the parcel must not open (Task 6).
2. A listing with `sellPrice` 0 or no `nativeItemId`: the stack is never taken (Task 5).
3. The inventory is full when a parcel is opened: what does not fit stays in the parcel (Task 9).
4. A request answers 401, 409 or nothing: the sale entry is kept, never handed back (Task 5).
5. The vault address or account changes while entries or a delivery are waiting: nothing is sent to the new one (Task 4).

## Status of what this waits on

- **Safe retries (#104): done.** #133 is on `main` (`43b59eb`), so `sell-direct` and `buy` take request keys. No task waits on it.
- **Game-scoped tokens (spec vault item 7):** Task 1 of the [Phase 1.5 plan](2026-12-28-phase1.5-server.md) builds it. Do not build it twice. `Core` already sends `gameId` on link.
- **Store terms check:** blocks Task 11 (automated real game) and publishing the mod. Nothing else.
- **Open PRs:** #135 and #136 change `sessions.go` and `queries.sql`; #138 and #141 change `itemsimport.go`. Tasks 1 and 2 rebase on whichever have merged. #140 adds the conformance test Task 8 extends.
- **Design issue:** `AGENTS.md` asks for one before building a new adapter. None is filed. The maintainer files it or asks for it to be filed.

## Order and parallel work

| Wave | Tasks (parallel within a wave) | Needs the game? |
|---|---|---|
| 1 | 1 origin checks, 2 no mixing, 3 price check, 4 `Core` client and CI | No |
| 1 | S spike (below) | **Yes** |
| 2 | 5 sell outbox, 6 delivery states (after 4); 7 migration (after 1-3) | No |
| 3 | 8 contract test, dashboard game picker (after 7) | No |
| 4 | 9 mod: sell box, delivery, shop (after S, 5, 6) | **To verify** |
| 5 | 10 hand play-through; 11 automated real-game test | **Yes** |

Task 7 must not merge before 1, 2 and 3: seeding Stardew first would open cross-game price holes.

## Task S: Spike on the Stardew test machine

A throwaway SMAPI mod that logs results. Run by hand. Nothing from the game is committed. Record answers in `adapters/stardew/SPIKE.md`; Tasks 5, 6 and 9 are corrected to match before Task 9 starts.

- [ ] Save data written at `Saving` is on disk with that save, and gone after quit-to-title without saving.
- [ ] `Saved` fires after the save file is written.
- [ ] `Constants.SaveFolderName` stays the same for one farm and differs between farms.
- [ ] Qualified ids of the v1 crops. Expected: parsnip `(O)24`, cauliflower `(O)190`, potato `(O)192`, wheat `(O)262`, pumpkin `(O)276`, beet `(O)284`, carrot `(O)Carrot`.
- [ ] Which installed mods can save mid-day (the refuse list for PLAT-1).

## Task 1: Items check out only to their own game

**Files:** Modify `vault/internal/api/sessions.go`; test `vault/internal/api/sessions_test.go`.

- [ ] Failing test `TestCheckoutToAnotherGameIsRefused`: a stored item with `origin_game` `minecraft`, a `stardew` import rule for `Material`. `POST /api/sessions {gameId:"stardew"}` answers 400 and the item stays `Stored`; `eligibility` for `stardew` answers `eligible:false`, reason `from another game`.
- [ ] In `evaluateEligibility(item, gameID, rules)` refuse when `item.OriginGame != gameID`; pass the game from both callers. Also enforce the rules' stored subcategory allow and deny lists here (the requirements list this as Phase 2 work), with one test per list.
- [ ] `go test ./...` passes. Commit.

## Task 2: Sales and stacks never mix games

**Files:** Modify `vault/db/queries.sql`, `vault/internal/db/queries.sql.go` (`sqlc generate`), `vault/internal/api/{shop,itemsimport}.go`; test `shop_test.go`, `itemsimport_test.go`.

- [ ] Failing test `TestSellTakesOnlyThisGamesItems`: 5 Potato from `minecraft`, 0 from `stardew`; `POST /api/shop/stardew/sell {subcategory:"Potato",quantity:1}` answers 400 and nothing changes.
- [ ] Failing test `TestImportDoesNotStackAcrossGames`: the same shape imported from two games makes two rows.
- [ ] Add `origin_game = ?` to `ListStoredItemsByOwnerAndSubcategory` and `GetStoredItemByOwnerAndShape` (and to the checked-out stack match if #141 has merged).
- [ ] `go test ./...` passes. Commit.

## Task 3: One price check across games

**Files:** Modify `vault/internal/api/adminshop.go`, `vault/db/queries.sql`; test `adminshop_test.go`.

**Rule:** for each subcategory, the lowest `buyPrice` across games stays above the highest `sellPrice`.

- [ ] Failing test `TestShopSaveRefusesACrossGameLoop`: with `minecraft` Potato at sell 2, buy 6, saving `stardew` Potato with sell 6, or with buy 2, answers 400 naming `Potato`; sell 5, buy 7 saves.
- [ ] Check inside the existing save transaction against other games' rows. `go test ./...` passes. Commit.

## Task 4: `Core` project, vault client and CI

**Files:** Create `adapters/stardew/{Core/,Core.Tests/,LICENSE,Stardew.sln}`, `.github/workflows/ci-stardew.yml` (path-filtered, actions pinned by SHA like the others). Modify `AGENTS.md` (repo map, licence line).

**Produces** (namespace `MmoCpg.Stardew.Core`):

```csharp
enum VaultOutcome { Ok, Pending, Refused, NotFound, Conflict, Unauthorized, NoAnswer }  // 200, 202, 400, 404/410, 409, 401/403, other
record VaultResult<T>(VaultOutcome Outcome, T? Value);
interface IVaultClient {
  // LinkStart, LinkPoll, GetShop, GetItems, GetWallet, SellDirect(id, qty, key), Buy(subcategory, qty, key),
  // CreateSession(itemIds), GetSession(id), Claim(id, claimId), Heartbeat(id, claimId, items), Reconcile(id, claimId, items)
  bool SupportsRequestKeys { get; }
}
class VaultSettings { string BaseUrl; string? Token; string? TokenBaseUrl; }  // token dropped when BaseUrl differs (AUTH-4)
```

Every method is `Task<VaultResult<T>>`. `LinkStart` sends `{"gameId":"stardew"}`. Sale entries and delivery records store the vault address and player id they were made with, and are skipped when either differs.

- [ ] Failing tests with a fake `HttpMessageHandler`: one per status mapping; `Claim` answering 200 HTML is not `claimed` (CON-2); the key and body of a retry are byte-identical; a changed address drops the token; an `http://` remote address raises the warning flag (AUTH-5).
- [ ] Implement with `HttpClient`. `dotnet test adapters/stardew` passes in CI. Commit.
- [ ] Add an empty `Mod/` that compiles in CI against [StardewModders reference assemblies](https://github.com/StardewModders/mod-reference-assemblies), with no secrets. If it cannot, write down why in `adapters/stardew/README.md`; Task 9 then compiles on the test machine.

## Task 5: Sell outbox

**Files:** Create `Core/SellOutbox.cs`; test `Core.Tests/SellOutboxTests.cs`.

**Produces:** `record SellCandidate(string NativeItemId, int Quantity, int Quality, bool HasModData, bool HasCustomName, bool IsPreserved)`; `record SellEntry(string Key, string NativeItemId, int Quantity)`; `SellOutbox.TryAdd(candidate, shop, out string? refusal)`, `Take(key)` (player takes it back before sleeping), `Task<IReadOnlyList<SellEntry>> FlushAsync(IVaultClient)` (returns the stacks to hand back). The entry list is serialised into the save data.

- [ ] Failing tests: refuses quality above 0, `modData`, custom name, preserved, unlisted id, `sellPrice` 0; `Ok` removes the entry; `Refused` returns it; `NoAnswer`, `Unauthorized`, `Conflict` keep it with the same key; a vault without `X-Request-Keys` gets nothing sent; reloading an older list and flushing again sends the same key.
- [ ] Implement. Keys are 32 hex characters. Tests pass. Commit.

## Task 6: Delivery states

**Files:** Create `Core/{Delivery.cs,DeliveryStore.cs}`; test `Core.Tests/DeliveryTests.cs`.

**Produces:** `record DeliveryRecord(string SessionId, string ClaimId, string FarmId, bool FullReturnSent)` in a file outside the save, written atomically before `Claim`; `record ParcelData(string SessionId, bool Sealed, List<ParcelItem> Items)` in the save data; `DeliveryMachine` with `StartAsync(itemIds, farmId)`, `HeartbeatAsync(farmId)`, `OnSaving(farmId) -> ParcelData?`, `OnSavedAsync(farmId, parcel)`, `ResumeAsync(farmId, parcel)` (load and return to title).

- [ ] One failing test per row of the spec's "what goes wrong" table, plus: nothing is given unless `claimed: true`; a failed first heartbeat gives nothing; `NoAnswer` keeps the parcel sealed; after `FullReturnSent` an older parcel for that session never opens; a second checkout that answers 409 resumes the existing session.
- [ ] Failing test `AbandonedSessionDiscardsTheParcelWithoutReporting`: before any quantity-0 report, `GetSession`; if status is `Abandoned`, discard the parcel and send nothing, leaving the items `Locked` for an admin. (This tightens the spec: after #135 a late report can answer 200 when an admin has already returned some items.) Add that sentence to the spec.
- [ ] Heartbeats send the claim id (#136). Implement; tests pass. Commit.

## Task 7: Stardew migration

**Files:** Create `vault/internal/migrations/sql/000NN_stardew_crops.sql`; modify `migrations_test.go` (`latestVersion`).

Proposed starting prices in coins (maintainer may change them). Shared types copy this project's Minecraft prices.

| Subcategory | Native id | Sell | Buy |
|---|---|---|---|
| Parsnip | `(O)24` | 2 | 6 |
| Cauliflower | `(O)190` | 6 | 16 |
| Potato | `(O)192` | 2 | 6 |
| Beetroot | `(O)284` | 2 | 6 |
| Carrot | `(O)Carrot` | 3 | 8 |
| Wheat | `(O)262` | 13 | 28 |
| Pumpkin | `(O)276` | 120 | 360 |

- [ ] Failing test: after migrating, each row resolves both ways (`ForwardLookup`, `ReverseLookup` with empty material), `stardew` has one import rule (`Material`), and the Task 3 rule holds across all listings.
- [ ] Write the migration with `Down`; `go test ./...` passes. Commit.

## Task 8: Contract test and dashboard

**Files:** Modify `vault/internal/api/adapter_conformance_test.go` (from #140); create `adapters/stardew/Core.Tests/ContractTests.cs`; modify `dashboard/src/views/{ShopView,CheckoutView,AdminView}.tsx`, any Minecraft wording in `LinkView.tsx`, and their tests.

- [ ] Add `stardew` to `conformanceGames`; assert an abandoned session reads back with status `Abandoned`.
- [ ] `ContractTests` start a real vault built from `vault/` with a seeded player, then sell, replay the same key (paid once), buy, check out, claim, reconcile 0. CI runs them on every PR touching `adapters/stardew/**` or `vault/**`.
- [ ] One game picker (`minecraft`, `stardew`) replaces the three `GAME_ID` constants; test that choosing Stardew calls `/api/shop/stardew`. `npm test` passes. Commit.

## Task 9: SMAPI mod

**Files:** Create `adapters/stardew/Mod/{ModEntry.cs,SellBoxMenu.cs,ShopMenu.cs,DeliveryController.cs,manifest.json}`. Depends on Task S answers. Ship as three PRs in this order: sell box, delivery, shop screen.

- [ ] Refuse to run in multiplayer, split-screen or beside a mid-day save mod, saying why. Link screen shows the one-time code; the token lives in SMAPI global data.
- [ ] Sell box: moves stacks into the outbox, writes it at `Saving`, flushes after `Saved`; read the inventory back after each move; never take equipped items.
- [ ] Delivery: wire `DeliveryMachine` to `Saving`, `Saved`, `SaveLoaded`, `ReturnedToTitle` and a heartbeat timer every 60 s that touches no game state. Give only what fits.
- [ ] Shop: buy with a request key, find the bought stack with `GetItems` (`originGame` `stardew`, `Stored`), then check it out. One action at a time; a second press does nothing.
- [ ] Check on the test machine: each row of the spec's crash table, with the vault's numbers read after each.

## Task 10: Hand play-through

- [ ] Sell an ore in Minecraft, buy a crop in Stardew with the coins, receive it, sell a crop back. This is the Roadmap "done when".

## Task 11: Automated real-game test (blocked)

Blocked on the store terms check. Then: a test mod loads a throwaway save, sells, sleeps, reloads, takes delivery and writes pass or fail, on a private machine that pulls reviewed commits itself and is not attached as a runner to this repository.

## Known limit, not a task

Delivered crops can be shipped for Stardew gold, and gold buys seeds that grow into coin crops. There is no direct exchange, but value can cross by way of goods. Prices are the only brake.
