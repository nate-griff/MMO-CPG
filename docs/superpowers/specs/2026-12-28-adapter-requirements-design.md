# Adapter requirements (Phase 1.1)

Date: 2026-12-28

**Status:** draft for the maintainer's review. Nothing here is built by this document. How to set up a Minecraft server is in [the setup notes](../../minecraft-server.md).

This is the blueprint for a new game adapter: what it must do, what the vault needs before it can, and how to check it. It is drawn from the vault and Minecraft mod on `main`, the [item custody rules](2026-12-28-item-custody-rules-design.md), and the bugs Phase 1 hit. The [translation notes](2026-12-28-cross-game-translation-design.md) cover what comes later.

## How to read it

- **Must** is required. **Should** can be skipped with a written reason.
- **Tier** is the [citizenship tier](https://github.com/nate-griff/MMO-CPG/wiki/Games#citizenship-tiers) a rule applies to: **All** (third class and up) or **2+** (second and first).
- **†** means the vault cannot do this yet. Until it can, the † part of a rule is not counted against an adapter; the rest of the rule is. See [Vault work these rules assume](#vault-work-these-rules-assume).

To start an adapter: read [the vault contract](#1-the-vault-contract), then every section for your tier, then [adding the game to the vault](#adding-the-game-to-the-vault).

## 1. The vault contract

An adapter talks to the vault's `/api` over HTTP with JSON. It does not hold rules about what may cross games; the vault decides that.

### Calls an adapter uses

| Step | Call | Notes |
|---|---|---|
| Link | `POST /api/adapter/link/start` `{gameId, subjectId?, subjectName?}`, then `POST /api/adapter/link/poll` `{code}` | The player enters the code on the dashboard. The optional subject is the in-game ID and name, for the admin page to show. Poll answers 202 while pending, 200 `{token, playerId}` once, 404 or 410 when the code is unknown or used up. The token works for that game only; with no `gameId` it is `minecraft` |
| Authenticate | `Authorization: Bearer <token>` | Every call below except the shop list |
| Preview import | `POST /api/players/me/items/import/preview` `{gameId, items[]}` | Writes nothing. One verdict per item |
| Import | `POST /api/players/me/items/import` `{gameId, items[]}` | At most 64 items, each at most 10,000 in quantity. Returns `imported` and `rejected` |
| Hold an unclear removal | `POST /api/players/me/items/import/hold` `{gameId, items[]}` | Keeps an item that may or may not have left the game as `Locked`, for an administrator |
| Read the vault | `GET /api/players/me`, `/me/items`, `/me/wallet`, `/me/vault-capacity` | |
| Mods to refuse | `GET /api/mods/{gameId}` | No sign-in, like the shop list |
| Check out | `POST /api/games/{gameId}/eligibility`, `POST /api/sessions` `{gameId, itemIds}` | One active session per player and game; a second gets 409 |
| Read a session | `GET /api/players/me/sessions/active?gameId=`, `GET /api/sessions/{id}` | Items the game has no catalog entry for are left out |
| Claim | `POST /api/sessions/{id}/claim` `{claimId}` | 200 `{claimed: true}`; 409 if another client holds it; 404 if not active |
| Heartbeat | `POST /api/sessions/{id}/heartbeat` `{claimId, items[]}` | Every 60 seconds. Once the session is claimed, 409 for another `claimId`; without one it keeps the session alive but `items` is ignored |
| Reconcile | `POST /api/sessions/{id}/reconcile` `{claimId, items[]}` | Closes the session. Also accepted late from the client that claimed it, while items are still locked |
| Shop | `GET /api/shop/{gameId}`, `POST .../buy`, `.../sell`, `.../sell-direct` | Buy and sell act on the vault; sell-direct acts on goods taken out of the game |

A token used for another game gets 403, and so does a player taken off the allowlist, except that they can still heartbeat and reconcile.

An item sent to import is `{nativeItemId, quantity, currentDurability?, maxDurability?, enchantments?: [{id, level}]}`. Enchantment levels also raise the computed tier.

A session read returns `{id, gameId, status, items: [{item, nativeItemId, durabilityFraction?}]}`. `item` is the vault record, including `id`, `quantity` and `tags`. Each enchantment is a tag, `enchant:<id>:<level>`, and `durabilityFraction` is the wear left, from 0 to 1.

Heartbeat and reconcile send `{items: [{itemId, quantity?, durability?, unconfirmed?}]}`. `quantity` is what stays in the vault, `durability` is a fraction from 0 to 1, and only reconcile reads `unconfirmed`.

### Rules

| ID | Requirement | Tier | Check |
|---|---|---|---|
| CON-1 | **Import in this order:** preview, remove from the game, confirm it left, save, then import. An item refused at preview, or not confirmed as removed, stays in the game. Preview reserves nothing, so import can still refuse, or fail, after removal. That item is lost, and the adapter must tell the player which one and why. | 2+ | Vault offline, vault full and unknown item refuse before removal. Fill the vault between preview and import; the player is told |
| CON-2 | **Claim before giving.** Give nothing unless the answer says `claimed: true`. An older vault can answer 200 with a web page. | 2+ | Point the adapter at a stub returning 200 HTML; nothing is given |
| CON-3 | **Report every item you sent into the game**, with the `quantity` that stays in the vault (`0` when all of it was given). An item left out of reconcile, or listed without a `quantity`, returns to `Stored` in full. Either mistake duplicates it. | 2+ | Claim, then read the vault: given items are gone |
| CON-4 | **Sent but not seen arriving** is reported as `unconfirmed: true`. The vault locks it. | 2+ | Drop the give; the item shows `Locked` |
| CON-5 | **Give only what fits.** Report the rest as still in the vault. | 2+ | Claim with a nearly full inventory |
| CON-6 | **Heartbeat only a session you have claimed and not yet closed.** After 5 minutes of silence its items are locked; a session never heartbeated returns to `Stored` after an hour. | 2+ | Kill the game after a claim; items end `Locked`, never `Stored` |
| CON-7 | **Handle each reconcile answer.** 200 is done (repeats are safe). 404 and the "session was abandoned" 409 are final. A report that arrives after the items were locked is still applied to the ones that are locked, if it carries the session's claim id. A 200 to such a late report does not mean every item in it was applied (one an administrator has settled is skipped), so never hand items out on it. "Claimed by another game client" means stop. 400 means the report itself is wrong. Anything else is retried. | 2+ | One test per answer |
| CON-8 | **Retry only under a request key.** Import, buy, sell and sell-direct take an `Idempotency-Key` header (16 to 64 letters, digits or hyphens). Send every retry of one request with the same key and body: the vault acts once and repeats its answer, and a key reused for anything else gets 409. Retry only a vault that sends `X-Request-Keys`. For import and sell-direct, keep an unanswered request on disk and send it again, but only if the removal is saved in the game. | All | Drop the response of one call; the retry changes nothing more |
| CON-9 | **Items move, never copy**, as in the custody rules. Stacks are one-way. | 2+ | Custody rules 1 and 2 |
| CON-10 | **Do not take what cannot be kept.** A stack carrying data the vault does not store stays in the game. † to store it | 2+ | A renamed item is refused and unchanged |
| CON-11 | **Never create or choose an item yourself.** Give exactly the native id the vault returns. | All | Code review |
| CON-12 | **Give the item back as it was.** Set wear from `durabilityFraction` and apply every `enchant:` tag your game has. Never repair an item or drop its enchantments. Keeping details that another game cannot use needs the saved copy. † | 2+ | Check out a worn, enchanted tool; it arrives with the same wear and enchantments |

## 2. Networking and hosting

| ID | Requirement | Tier | Why | Check |
|---|---|---|---|---|
| NET-1 | The vault address is a setting the player can change without rebuilding. | All | #37, #47 | Point it at a second vault |
| NET-2 | Both hosting shapes work: `https://` behind a reverse proxy (the recommended one) and plain `http://` direct. | All | Self-hosting | Run against both |
| NET-3 | Should offer HTTP/2 on `https://`, falling back to HTTP/1.1. Use HTTP/1.1 on `http://`. | All | #46, #57 | Check the negotiated version |
| NET-4 | Every call has a connect timeout and a total timeout that covers the whole answer (Minecraft uses 3 s and 10 s). | All | #46 | A hung vault produces an error, not a wait |
| NET-5 | Keep requests under 1 MiB, and tell a refusal (400) apart from a broken vault. | All | #110 | Send an oversized batch |

## 3. Crash safety and persistence

| ID | Requirement | Tier | Why | Check |
|---|---|---|---|---|
| SAFE-1 | When a failure cannot be avoided, lose the item; never copy it. | All | Custody rule 1 | Kill the game at each step of import and claim |
| SAFE-2 | Write the claim to disk before the first give, with its claim id, and write it atomically. After a restart, never give that session again. | 2+ | #60, #88 | Kill mid-claim, restart, try to claim |
| SAFE-3 | Keep a failed reconcile and offer a retry until the vault gives a final answer. | 2+ | #60, #106, #116 | Vault offline at close, then back |
| SAFE-4 | Save the game after removing or giving items, before telling the vault, where the adapter controls saving. | All | #20 | Kill without saving; nothing is in both places |
| SAFE-5 | Do not rely on the local record alone, since a player can edit it. The vault's claim lock is the backstop: a restarted client has a new claim id and is refused. A saved claim id is for reconciling only, never for claiming again, because the vault accepts a repeat claim with the same id. | 2+ | #89 | Delete the local record and claim again |

## 4. Threading and feedback

| ID | Requirement | Tier | Why | Check |
|---|---|---|---|---|
| THR-1 | No network call runs on the game's main or render thread. | 2+ | #27, #41 | With a vault that answers after 10 s, the game keeps drawing on every button |
| THR-2 | A bulk action must not block single clicks or screen loads. | 2+ | #42, #46, #81 | Sell a full inventory and click elsewhere |
| THR-3 | Show that a call is in progress and block a second press. | 2+ | #27, #68 | Double-click every action button |
| THR-4 | Run one inventory-changing action at a time, and stop if the player leaves, dies or changes world. | 2+ | #60, #78 | Quit during a bulk import |

## 5. Sign-in and linking

| ID | Requirement | Tier | Why | Check |
|---|---|---|---|---|
| AUTH-1 | Link with the vault's one-time code. No game collects a Discord password or a pasted token. | All | #32 | Review the link screen |
| AUTH-2 | Codes and tokens travel in the body or header, never in a URL, and are never logged. | All | #72 | Search logs after linking |
| AUTH-3 | Keep the token in the game's private config, never in a save or world that gets shared. | All | Linking | Copy a world; no token in it |
| AUTH-4 | Bind the token to the vault address it came from, and drop it when the address changes, however it changes. | All | #47 | Edit the config file and restart |
| AUTH-5 | Should warn before sending a token over `http://` to a machine other than this one. | All | NET-2 | Set a remote `http://` address |
| AUTH-6 | A token works for one game and only the calls above, can expire, and can be revoked by the player. | All | #32 | A revoked token gets 401 |
| AUTH-7 | A link code is random (at least 64 bits), works once, expires within 10 minutes, and starting a link is rate limited. The vault does this today; anything else that issues codes, such as a server for unmodded clients, must too. Stop polling once the code is used or expired. | All | #32 | A used code and an expired code are both refused |

## 6. Platform robustness

| ID | Requirement | Tier | Why | Check |
|---|---|---|---|---|
| PLAT-1 | Do not assume an unmodified game. If another mod or plugin can replace a command or hook, detect the failure or allow an override. | All | #34 | Run beside the common server plugins |
| PLAT-2 | Check permission before removing or giving anything, and refuse with a reason. | All | #59 | Act without the permission |
| PLAT-3 | Confirm every removal and gift by reading the game state back. | 2+ | #78, #83 | Make the command fail silently |
| PLAT-4 | Handle singleplayer and dedicated servers separately where saving or authority differs. | All | #35, #43 | Run both |
| PLAT-5 | When the vault is older than the adapter, say so and change nothing. | All | #118 | Run against the previous vault release |
| PLAT-6 | Leave equipped gear alone unless the player picks it. | 2+ | #118 | Bulk sell while wearing armor |

## 7. Data from outside the game

A mod runs with the player's own permissions. Treat everything it receives as data that may be wrong or hostile: vault answers, messages from a game server or another player's mod, and items that began in another game.

| ID | Requirement | Tier | Check |
|---|---|---|---|
| DATA-1 | **Nothing received is run.** Read it into fixed shapes. No script, `eval`, or deserializer that lets the data choose which type or class to make. | All | Code review |
| DATA-2 | **Never paste received text into a command, script or markup.** Build from values the game has parsed: an item or enchantment id that the game's own registry knows, and numbers held within bounds. | All | An id carrying extra syntax gives nothing and runs nothing |
| DATA-3 | **Files have fixed names** in the mod's own folder or the game's save data. No received value becomes part of a path. | All | Code review |
| DATA-4 | **Open nothing without the player's say.** Only `http` and `https` links, only after a button press and a prompt that shows the full address. Never start a program or a download. | All | A server that sends another kind of link gets no button |
| DATA-5 | **Set limits** on how much of an answer is read (both adapters use 4 MiB) and on message lengths. An answer over a limit, or one that cannot be read, is a failed call. | All | Point the adapter at a stub that sends a very large answer |
| DATA-6 | **Show received text as plain text**, never as formatting that can be clicked or that the game acts on. | All | Code review |
| DATA-7 | **Do not follow redirects**, and send a token or secret only to the vault it belongs to. | All | A stub that redirects receives nothing further |
| DATA-8 | **A release can be checked.** Publish a checksum and a signed build record beside each download, and tell players how to check them. | All | Follow the published steps on a release |

## Tiers at a glance

- **Third class:** value moves at entry or exit, with no in-game screen and no items. Meets the All rows. It cannot be earned until the vault has the currency conversion it needs. †
- **Second class:** adds an in-game screen, common items both ways and selling. Meets All and 2+.
- **First class:** adds a full, maintained catalog and a balanced shop. Meets All and 2+.

A tier is earned when the adapter passes the checks, not when it is planned.

## Adding the game to the vault

A new game needs more than a mod. Today:

1. Pick a `gameId`. There is no game registry; the id is a string.
2. Add catalog rows (`game_item_mappings`), import rules (`import_rules`) and shop prices (`shop_listings`) in a new numbered migration. Each catalog row points into the shared item list (`item_types`): reuse its names, and insert the missing ones first. The admin site edits catalog and prices, not import rules, and adds new names to the list itself.
3. A game can give an item only if its catalog has the exact category, subcategory and material. One native id per combination. The vault also refuses an item that came from another game.
4. Add the game to `GAMES` in `dashboard/src/games.tsx`, which the checkout, shop, link and admin screens read.
5. Check the publisher's terms before hosting a public server ([#120](https://github.com/nate-griff/MMO-CPG/issues/120) for Minecraft).

## Vault work these rules assume

| Work | Rules | Needed by |
|---|---|---|
| Tokens scoped to a game and role, with expiry and revoke | AUTH-6 | Phase 1.5. Built |
| A way for a game server to identify itself and act for linked players | [Phase 1.5](#phase-15-alongside-this) | Phase 1.5. Built |
| Record whether a client or a server vouched for each item and coin | translation notes, Trust | Phase 1.5. Built, as a record only |
| Enforce subcategory allow and deny lists | ImportRule | Phase 2. Built |
| Keep one game's item details from being stacked or sold as another's | custody rule 3 | Phase 2. Built |
| One price check across all games | custody rule 7 | Phase 2. Built for admin price changes, not for prices a migration adds |
| Saved native copy and an identity that follows an item across a trip | CON-10, custody rules 2 and 3 | Before items cross games |
| Currency conversion | Third class | Phase 4 |

## Phase 1.5 alongside this

Phase 1.5 is the Fabric server mod that makes a dedicated server, not the player's client, the thing the vault trusts (#18, #90; #89 closes with it; vanilla clients are Phase 1.6).

**What it needs:** a server entrypoint in the same jar as the client mod, built from `adapters/minecraft` (`src/main` for the server and what both share, `src/client` for the client); a client-to-server protocol for claim, import, buy and sell (#90, [design](2026-12-28-phase1.5-server-design.md#protocol-90)); server-side inventory changes with no `op`; the claim and retry records moved to the server; and dedicated-server tests.

**What it takes from 1.1:** sections 1 to 4 and 6 apply, with "the game" read as the server. Signing in changes: the Link and Authenticate calls and section 5 assume a token that belongs to one player, and the server has its own credential instead. Its protocol builds on the [decisions](#decisions): that credential, the request key first, and imports trusted within one vault only.

**Can it run alongside?** Yes, and the [wiki Roadmap](https://github.com/nate-griff/MMO-CPG/wiki/Roadmap) says it may. The #90 design can run while this is reviewed, and server mod code follows the request key.

## Decisions

Made by the maintainer on 2026-12-28, and built in Phase 1.5.

| Question | Decision |
|---|---|
| How does a game server prove who it is? | It has its own credential, and each player approves the link once |
| May a client-only adapter still import? | Yes, into the vault it is linked to. Nothing from another vault is trusted until federation, much later. This replaces the earlier limit to solo or friends' vaults |
| Is the request key required before 1.5 ships? | Yes, it is built first |

## Open decisions

| # | Question | Recommendation |
|---|---|---|
| 1 | One document, or an overview plus five (#48 to #54)? | One. Close those issues against it |
| 2 | Must third-class adapters meet the whole document? | No, only the All rows |
| 3 | File the Phase 1 gap audit (#55) publicly, now the repo is public? | Yes for ordinary gaps; report security ones privately (`SECURITY.md`) |
