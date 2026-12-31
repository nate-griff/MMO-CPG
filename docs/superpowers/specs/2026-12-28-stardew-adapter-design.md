# Stardew Valley adapter (Phase 2): design

Date: 2026-12-28

**Status (2026-12-29):** the maintainer made the [decisions](#decisions) on 2026-12-28, and version one is built: the [adapter](../../../adapters/stardew) and the [vault and dashboard work](#vault-and-dashboard-work) it needs. It first shipped, as an early test build, in [v0.3.0](../../releases/v0.3.0.md). Selling, buying and delivery have been tried by hand in a real game, with the menu the Vault tab replaced. Quitting before sleep, a crash, opening a parcel with a full inventory and the co-op refusal have not been tried there, and nobody has yet spent coins across the two games.

**2026-12-30:** the shop now lists far more than the seven crops below, including ores and gems. What it sells and buys back, and why, is in [Stardew Valley's shop](../../economy/stardew-shop.md), which replaces the lists under [what converts to coins](#what-converts-to-coins).

Read with the [adapter requirements](2026-12-28-adapter-requirements-design.md), the [item custody rules](2026-12-28-item-custody-rules-design.md) and the [translation notes](2026-12-28-cross-game-translation-design.md). Rule ids such as CON-1 come from the requirements.

## Goal

The [Roadmap](https://github.com/nate-griff/MMO-CPG/wiki/Roadmap)'s "done when": sell an ore in Minecraft and spend the coins in Stardew's shop. Value crosses as coins. Items do not.

## Scope of the first version

| In | Out, for later |
|---|---|
| Sell crops for coins | Storing Stardew items in the vault |
| Buy from the Stardew price list with coins, and receive the goods in game | Tools, weapons, rings, boots, clothing |
| Link, balance and delivery screens in game | Item-to-item transfer between games |
| Singleplayer | Multiplayer and split-screen |
| | Converting between coins and Stardew gold |

This reaches the roadmap goal. It may not count as second class, which asks for "common items both ways": goods come in by purchase and leave by sale, but none are stored. Storing stackable items is the next step after v1.

## Platform

As of 2026-12-28: Stardew Valley 1.6.15, SMAPI 4.5.x, mods are .NET 6 class libraries built with `Pathoschild.Stardew.ModBuildConfig`. Recheck before building.

```
adapters/stardew/
  Core/        vault client, outbox and delivery state, rules; no game or SMAPI types
  Core.Tests/
  Mod/         SMAPI mod: events, inventory, menus
  LICENSE      LGPL-3.0, like the Minecraft adapter
```

Game, SMAPI and MonoGame files are never committed, cached or published.

`gameId` is `stardew`. Native item ids are qualified ids, such as `(O)24`.

## The one hard difference: the game saves overnight

Stardew writes its save when the player sleeps, and once when a farm is created, before the first day starts ([save checks](../../../adapters/stardew/SPIKE.md)). Quitting before sleeping throws the day away. So anything removed or given during a day is not real yet, and telling the vault at once would copy items (sell, quit, keep the crop and the coins).

The design settles everything at the save.

### Selling

1. The player moves stacks into a **vault sell box**, a mod menu. The mod holds them, each with a request key, and writes them into the save data. The player can take them back until they sleep.
2. Nothing is sent during the day. Quitting without sleeping reverts the box with everything else.
3. After the `Saved` event, the mod calls `sell-direct` once per entry with its key.
4. Success removes the entry. A refusal (400) returns the stack to the player. No answer keeps the entry, to retry with the same key.

**This needs the request key ([#104](https://github.com/nate-griff/MMO-CPG/issues/104)), which the vault now has.** A removed entry is only saved at the next sleep. If the player quits first, the reload still holds it and sends it again. The vault must recognise the key and pay once.

The box is checked against `GET /api/shop/stardew` when a stack goes in, since `sell-direct` has no preview.

### Buying and delivery

**A parcel turns into items only after the vault has recorded them as gone.** Until then it is sealed.

1. The player buys in game or on the dashboard. A purchase creates a vault item; checkout creates a session.
2. In game the player orders the delivery. The mod writes the session id, claim id and farm (the save folder name) to its own file outside the save, then claims. While that farm is loaded it heartbeats from a timer that touches no game state.
3. At `Saving`, the mod puts the goods into a **sealed parcel** in the save data, naming the session. If the vault has already said the session is no longer active, it cancels the delivery and makes no parcel.
4. After `Saved`, it reads the session (`GET /api/sessions/{id}`). If it is `Active`, the mod heartbeats and, only on a 200, reconciles with quantity 0 for what is in the parcel; a 200 to that report unseals it. If the session is `Reconciled`, an earlier report landed without its answer, so the parcel unseals, unless the mod has recorded a full return. If it is abandoned, the mod discards the parcel and reports the full quantities. A final refusal (404, or claimed by another client) discards it. No answer leaves it sealed, to retry from the read.

   The mod never reports quantity 0 to an abandoned session. The vault applies such a late report only to the items still `Locked`, and its 200 does not say which those were, so an item an admin had already returned would be in the parcel too.
5. The next morning, or once the vault has answered, the player opens the parcel. That move happens wholly inside the save, so the vault is not involved.

| What goes wrong | What the mod does |
|---|---|
| Quit to title before the parcel is saved | Reconcile the full quantities: everything stays in the vault |
| Crash before the save | When **the same farm** next loads there is no parcel, so reconcile the full quantities |
| Crash after the save, before reconcile | When the same farm loads it has a sealed parcel, so settle it as in step 4 |
| Another farm is loaded in between | Leave the delivery alone: no heartbeat, no reconcile |
| The vault hears nothing for over 5 minutes (crash, sleeping computer, outage) | The items are `Locked`. Drop the delivery: no new parcel, discard a sealed one, and report the full quantities, which returns what is still `Locked` |

Returning `Locked` items is safe, because a sealed parcel never opens once the session is abandoned. The mod tells the player that the delivery was cancelled.

The vault answers 200 to any repeat reconcile of a closed session. So once the mod has sent a full return for a session, it records that outside the save and never opens a parcel for it, even from an older or copied save.

The claim id on disk is used only to reconcile, never to claim again (SAFE-5).

## What converts to coins

Coins are earned by selling and spent by buying. Selling uses the item up.

**Sellable in v1:** a short list of base crops, normal quality only, with no custom data. Higher quality is refused, so nobody sells a better crop at the basic price; it is still worth more in game. Flowers, fruit, artisan goods, ores and gems wait.

Gems and ores stay out because the game can produce some of them with no further effort, and Minecraft pays 2,200 coins for a diamond.

**Prices** follow [crop pricing](../../economy/crop-pricing.md): a farm tile earns about the same per hour of real play in Stardew as in Minecraft, and a crop's buy price stays above its highest sell price in every game (custody rule 7). The price table is written for this project, not copied from the game's data.

**Stardew gold** has no exchange with coins. Late-game gold is plentiful enough to swamp the coin economy.

## Item characteristics to keep

v1 stores nothing, so it refuses anything it would have to flatten (CON-10): quality above normal, any `modData`, custom names, preserved or flavoured items, and all equipment.

When storage arrives, the saved copy of a Stardew item must carry:

| Item | Characteristics |
|---|---|
| Any stack | qualified id, quantity, quality, `modData` |
| Flavoured goods | source item, colour |
| Tools | upgrade level, enchantments, attachments |
| Weapons | forges, enchantment, appearance changes |
| Rings and boots | combined rings, boot stats from tailoring |
| Clothing | dye colour |

`modData` does not stop stacks merging, so it cannot mark individual stacked items. Stacks stay one-way (custody rule 1). Exact field names need checking against the game.

## Multiplayer

v1 worked only in singleplayer. Co-op over the network was added on 2026-12-31 and has its own [design](2026-12-31-stardew-coop-design.md). Split screen is still refused.

## How the requirements are met

| Rules | Stardew |
|---|---|
| CON-1 | Sales remove, confirm, save, then call. No gear import in v1 |
| CON-2, 3, 6, 7 | Claim before the parcel; report every item; heartbeat only an open claim; report quantity 0 only to an `Active` session; unseal only once that report is in, and drop the delivery on a final refusal |
| CON-4, 5 | The parcel is mod data with no size limit, so there is nothing sent but unseen |
| CON-8 | Request keys on sell and buy (#104) |
| CON-9 to 12 | Vault ids only; no equipment, so no wear or enchantments to restore yet |
| NET-1 to 5 | Vault address in settings; `HttpClient` with 3 s connect and 10 s total timeouts; HTTP/2 over `https://` |
| SAFE-1 to 5 | As above |
| THR-1 to 4 | Async calls; results applied on the game thread in `UpdateTicked`; one action at a time |
| AUTH-1 to 5, 7 | One-time link code; token kept in SMAPI's global data, outside saves and the `Mods` folder. Steam or GOG cloud sync may copy it to the player's own cloud |
| AUTH-6 | The vault expires a token after 90 idle days and lets the player unlink. The vault ties each token to one game |
| PLAT-1 | Refuse to run beside known mid-day save mods, which break the overnight assumption. A vault administrator can unblock one, at the players' risk |
| PLAT-2, 4 | No permission system. In [co-op](2026-12-31-stardew-coop-design.md), a farmhand takes nothing as saved until the host's mod confirms it |
| PLAT-3, 6 | Read the inventory back after each move; never take equipped items |
| PLAT-5 | If the vault lacks request keys, say so and change nothing |

Client trust: a player can edit a save or restore an old one and sell the same crops again. That cannot be prevented from the client. A vault trusts imports and sales from any client linked to it, so give accounts only to people you would trust with that; nothing from another vault is trusted until federation ([Phase 1.5 design](2026-12-28-phase1.5-server-design.md#trust)). This replaces [Decisions](https://github.com/nate-griff/MMO-CPG/wiki/Decisions) #24, the limit to solo or friends' vaults.

## Vault and dashboard work

All of these are built. In the order planned:

1. Request keys on `sell-direct` and `buy` (#104). Keys must be kept long term, since a restored save can resend one months later.
2. Refuse to check an item out to any game but its origin, until item transfer is designed. Today a purchase in one game's shop can be checked out to another that has the same type, at whatever price was lower.
3. Keep `sell` from mixing games' goods, and keep imports from stacking across games (custody rule 3).
4. One price check across all games when an admin saves prices (custody rule 7).
5. A numbered migration with Stardew catalog rows, import rules (`Material` only) and shop prices.
6. Dashboard: a game picker wherever `minecraft` is hardcoded.
7. Adapter tokens tied to a game.

## Testing by agents

| Layer | What it covers | Where |
|---|---|---|
| 1 | `Core` unit tests: outbox, delivery states, every crash row above, vault client | Public CI, every PR |
| 2 | Contract tests against a real vault | Public CI, every PR |
| 3 | Compile the mod against [StardewModders reference assemblies](https://github.com/StardewModders/mod-reference-assemblies), with no secrets | Public CI, every PR |
| 4 | Real game: a test mod loads a throwaway save, sells, sleeps, reloads, takes delivery, and writes pass/fail | A private machine with the maintainer's own copy, on demand |

Layers 1 to 3 run in CI. Layer 4 is not built: real-game testing so far is by hand, with the mod's [checker](../../../adapters/stardew/README.md#checking-it-in-the-game).

Before layer 4 is automated, check the terms of the store the copy came from: Steam's agreement limits bots and scripts.

Cloud runners cannot do layer 4: the game is paid and its files must not reach a public repository, its caches or its artifacts. Do not attach that private machine as a runner to this repository; it should pull reviewed commits itself and publish only results. [JunimoServer](https://docs.junimoserver.com/developers/testing/e2e-testing.html) shows the game can be driven this way, though its harness is built for its own project.

## Build order

1. Vault items 1 to 4.
2. Spike in a real game: save data written at `Saving` persists with that save; `Saved` fires after the file is on disk; quit-to-title behaves as above; the save folder name identifies a farm.
3. `Core` with layer 1 to 3 tests.
4. Sell box, then delivery, then the shop screen.
5. Check the store's terms on automated play, then run the layer 4 test, then a hand play-through.

Steps 1 to 4 are done. Of step 5, only the hand play-through has started.

## Before publishing the mod

Check the current terms of the store the game was bought from and of any mod site, including its rules on mods that connect to a server, paid access and AI-written code.

## Decisions

Made by the maintainer on 2026-12-28. Decisions 1 to 7 are built. For 8, real-game testing is still by hand.

| # | Question | Decision |
|---|---|---|
| 1 | What is in the first version? | Selling and buying. No Stardew items are stored yet |
| 2 | When do sales and purchases take effect? | Sales pay when the player sleeps, and purchases arrive the next morning |
| 3 | Multiplayer? | Singleplayer only at first |
| 4 | Request keys (#104)? | Built before this adapter |
| 5 | Where can items be checked out to? | Only the game they came from, for now |
| 6 | Coins and Stardew gold? | No exchange |
| 7 | Which crop quality sells? | Normal quality only at first |
| 8 | Where do real-game tests run? | A private machine with the maintainer's own copy, after checking the store's terms before automating |

Per `AGENTS.md`, a new adapter starts with a design issue. This one's is [#151](https://github.com/nate-griff/MMO-CPG/issues/151).
