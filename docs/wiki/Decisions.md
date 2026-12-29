# MMO CPG — Decisions Log

## Confirmed

| # | Decision | Choice | Why |
|---|---|---|---|
| 1 | Anchor game | Minecraft | Already owned; mature modding; easy dedicated servers |
| 2 | Checkout UX (MVP) | Web dashboard: pick a game, see which items are eligible and why, choose what to bring | Simplest to build. A lobby client waits for Phase 6 |
| 3 | Vault hosting | Self-hostable from day one, single instance, no federation at MVP | Avoids cross-instance trust problems before the core works |
| 4 | Identity | Discord OAuth | The community likely has Discord already |
| 5 | Multiplayer | **Not required.** A singleplayer world is a valid target | Removes multiplayer maturity as a disqualifier |
| 6 | Game order | Minecraft → Stardew Valley → Rust → Fallout 4 | Rising difficulty: singleplayer with no hosting, then a server, then a very deep item system ([Games](Games)) |
| 7 | Name | Keep "MMO CPG" / `MMO-CPG` for now | Renaming later is cheap |
| 8 | Repo governance | Public since 2026-12-28; sole CODEOWNER @nate-griff; GPL-3.0 (vault, dashboard), LGPL-3.0 (adapters); `main` needs a PR and owner review, admins may bypass | Workable solo, ready for contributors |
| 9 | Vault stack | Go, one static binary; SQLite with `sqlc` and `goose`; React dashboard embedded ([design](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-07-30-phase0-implementation-design.md)) | One binary, one container, one database file |
| 10 | Currency priority | Coins ship first (Phase 0.5); item transfer comes later with its own design (revised 2026-12-28) | Far less work per game than translating items |
| 11 | Citizenship tiers | Three tiers ([Games](Games#citizenship-tiers)) | A shared bar for every adapter |
| 12 | Community hosting vs. federation | Community hosting (Phase 5.5) distributes game servers behind one vault, never item custody. #3 is unchanged | Shares hosting cost without federation |
| 13 | Admin backend | A separate surface gated by a Discord-ID allowlist in `.env`; manages the economy and shop (amended by #18) | Operators must tune numbers, and this surface can affect the currency supply |
| 14 | Wallet | A `wallets` table (balance ≥ 0) plus a `wallet_transactions` ledger written in the same transaction | Disputed or buggy changes can be traced |
| 15 | Slot pricing | Exponential: `round(50 × 1.15^(band-1))` per 5 slots, 25 to start, 1000 max, all tunable | Cheap early expansions and a lasting coin sink |
| 16 | Admin process | One binary, two listeners, one database and session store. The allowlist is loaded at startup and checked on every request | Simplest correct option (settled former question I) |
| 16a | Allowlist key (amends #16) | Discord **user ID**, not username | Usernames can be re-claimed, which would hand admin access to a stranger |
| 17 | Minecraft trust | A server-authoritative mod (Phase 1.5, `v0.2.0`) is the recommended deployment for a shared economy | A player's own game can cheat, for example by spawning items and selling them |
| 17a | No command dispatch on servers (amends #17) | The server mod uses its own network channel and changes inventories directly, not `/give` or `/item` | Those commands need `op`, and an `op` can self-grant ([#90](https://github.com/nate-griff/MMO-CPG/issues/90)) |
| 18 | Admin origin (amends #13, #16) | Its own hostname, app, Discord login and cookie ([design](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-08-18-admin-subdomain-design.md)) | A different port broke under TLS and was not separate enough |
| 19 | Item custody | Items move and are never copied. When a failure is unavoidable, the item is lost, not duplicated. Stacked goods are one-way. The vault database is the only record of ownership ([rules](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-item-custody-rules-design.md)) | The rule every adapter and schema change follows |
| 20 | Translation | One shared item list; details such as enchantments are kept; wear and destruction carry home; fixed, reviewed tables, with no AI choosing an item during a move ([notes](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-cross-game-translation-design.md)). Not built | One table per game, and the same input gives the same result |
| 21 | Cross-game prices | Lowest buy price stays above highest sell price across all games, checked on save ([PR #145](https://github.com/nate-griff/MMO-CPG/pull/145), `v0.2.0`) | No endless buy-here, sell-there loop |
| 22 | Order of work | Phase 1 release, then 1.1; 1.5 may run alongside | The adapter blueprint comes next |
| 23 | Server identity | A game server has its own credential; each player approves it once ([PR #153](https://github.com/nate-griff/MMO-CPG/pull/153), `v0.2.0`) | One player's token does not fit a server acting for many |
| 24 | Trusted clients | A vault trusts imports and `sell-direct` from any linked client or approved server. Nothing from another vault until federation (settled former question J) | It cannot check reports, so only give accounts to people you trust |
| 25 | Safe retries | Request keys for import and sell, before Phase 1.5 ([PR #133](https://github.com/nate-griff/MMO-CPG/pull/133), `v0.2.0`) | A retry must not act twice |
| 26 | Monetization | Only access to the maintainer's own servers may ever be paid for | Covers hosting |
| 27 | Merge review | A fresh agent that did not write the change reviews every PR. A clean review merges without asking the maintainer; other PRs go to them, as do release tags ([process](https://github.com/nate-griff/MMO-CPG/blob/main/docs/merge-review.md)) | Independent check, with a human say where there is risk |
| 28 | Recovering Locked items | An admin returns or discards them; the claiming client's late report also settles them ([#5](https://github.com/nate-griff/MMO-CPG/issues/5) closed; former question C) | Phase 5 may revisit |
| 29 | Adapter requirements format | One document; third class meets only the all-tier rules ([PR #126](https://github.com/nate-griff/MMO-CPG/pull/126)) | Simpler than six documents |
| 30 | Stardew first version | Sell crops and buy from the price list; store no Stardew items | Least to build to spend Minecraft coins in Stardew |
| 31 | Stardew trade timing | Sales pay when the player sleeps; purchases arrive next morning | Stardew saves only overnight |
| 32 | Stardew multiplayer | Singleplayer only at first | A farmhand is saved only when the host saves |
| 33 | Request keys and Stardew | Built before the Stardew adapter ([PR #133](https://github.com/nate-griff/MMO-CPG/pull/133)) | A sale resent after a reload must pay once |
| 34 | Checkout target | Only the game an item came from, for now ([PR #143](https://github.com/nate-griff/MMO-CPG/pull/143), `v0.2.0`) | Item transfer is not designed |
| 35 | Coins and Stardew gold | No exchange | Late-game gold would swamp coins |
| 36 | Stardew crops | Normal quality only at first | A better crop is never sold at the basic price |
| 37 | Stardew real-game tests | On a private machine with the maintainer's own copy, after checking the store's terms before automating | Paid game; its files can't go in a public repo |
| 38 | Minecraft packaging | Client and server mod are one jar ([PR #148](https://github.com/nate-griff/MMO-CPG/pull/148), `v0.2.0`) | Replaces a separate server-mod layout |
| 39 | Client-vouched value on servers | May be used through a server on the same vault (settled former question O) | Follows from #24 |
| 40 | Crop prices | A farm tile earns about the same per hour of real play in either game, with Minecraft sell prices as the anchor ([method](https://github.com/nate-griff/MMO-CPG/blob/main/docs/economy/crop-pricing.md), [PR #166](https://github.com/nate-griff/MMO-CPG/pull/166), `v0.2.1`) | A slow crop has to pay more than a fast one |

## Open

| # | Question | Status |
|---|---|---|
| D | Cross-game exchange rates and balanced shop prices | Default Minecraft and Stardew tables ship, not play-tested at scale. Rates for other games are unset (price rule: #21) |
| F | Auction house fees, durations, bid steps, buy-it-now | Unscheduled ([Economy](Economy#auction-house-unscheduled)) |
| G | How community hosts hide their IP ([#12](https://github.com/nate-griff/MMO-CPG/issues/12)) | Needs design before Phase 5.5 |
| H | Community server standards and attribution ([#13](https://github.com/nate-griff/MMO-CPG/issues/13)) | Needs design before Phase 5.5 |
| K | How an unmodded client links ([#16](https://github.com/nate-griff/MMO-CPG/issues/16)) | Likely a `/vault link` command with a one-time code |
| L | Chest screen or chat commands for unmodded clients ([#17](https://github.com/nate-griff/MMO-CPG/issues/17)) | Possibly chat first, chest later |
| N | Do upgrades earned in another game carry home? ([#124](https://github.com/nate-griff/MMO-CPG/issues/124)) | Not kept for now (#20). Decide before item transfer is designed |

Question M (the server protocol) is settled in the [Phase 1.5 design](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-phase1.5-server-design.md) and shipped in `v0.2.0`.

## Deferred or ruled out

- Avatar portability and a first-person hub client: Phase 6 at the earliest.
- Federation: only if communities want it (not the same as community hosting, #12).
- Blockchain and NFTs: ruled out.
- Mojang usage terms: to settle before hosting a public server ([#120](https://github.com/nate-griff/MMO-CPG/issues/120)).
- An official public server: waits on G and H.
