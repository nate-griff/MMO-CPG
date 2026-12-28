# Minecraft Adapter

The Minecraft adapter is a client-side [Fabric](https://fabricmc.net/) mod that lets you push items from your Minecraft world into your vault and pull them back out, entirely from in-game — no web dashboard required for day-to-day use. It's the [Roadmap](Roadmap) Phase 1 anchor-game adapter: the first proof that the vault's canonical item schema holds up against a real game.

See [Games](Games) for where Minecraft stands against the citizenship-tier framework, and [Roadmap](Roadmap)'s Phase 1 / Phase 1.5 / Phase 1.6 entries for what's implemented now versus what's planned next.

## What it does

- **Link** your Minecraft session to your vault account (Discord login via the web dashboard).
- **Import** items from your inventory into the vault.
- **Check out** vault items and **claim** them back into a Minecraft world — the same item, or a different world/session, whenever you want.
- **Buy and sell** an allowlisted set of resources through an in-game shop, for vault coins.
- See your coin balance at a glance, always, without opening any menu.

Everything happens in a single in-game screen (default keybind **V**, or type **`/vault`** in chat).

## Requirements

- Minecraft **26.2**
- [Fabric Loader](https://fabricmc.net/use/) **0.19.3 or newer**
- [Fabric API](https://modrinth.com/mod/fabric-api) for Minecraft 26.2
- Java **25 or newer** (Minecraft 26.2 already requires this)
- A running vault instance to link to — either your own (see [Self-Hosting](Self-Hosting) to set one up, and [Architecture](Architecture) for the model behind it), or one someone else has invited you to.

## Installing

1. Install Fabric Loader for Minecraft 26.2 following [Fabric's own instructions](https://fabricmc.net/use/).
2. Download `fabric-api-*.jar` for 26.2 and drop it in your `mods` folder.
3. Download the latest `mmo-cpg-minecraft-*.jar` from this repo's [Releases page](https://github.com/nate-griff/MMO-CPG/releases) and drop it in the same `mods` folder. (Every tagged release — including betas and release candidates — publishes this jar automatically; see [RELEASING.md](https://github.com/nate-griff/MMO-CPG/blob/main/RELEASING.md) if you're building from source instead.)
4. Launch Minecraft with the Fabric profile. The mod has no server-side component to install for Phase 1 — see [Multiplayer and server-side caveats](#multiplayer-and-server-side-caveats) below for what that does and doesn't mean.

### Pointing it at a non-default vault

By default the mod talks to a vault running at `http://localhost:8080` — the right default if you're running the vault on the same machine you're playing on. To point it at a different vault (a friend's instance, a remote server behind a proxy, etc.) you have two options:

- **In game:** click the **Vault Settings** button in the bottom-left corner of the Minecraft **title screen**, type the vault's address, and save. It takes effect without restarting the game. It's deliberately only offered on the main menu, not inside a world.
- **By editing the config file:**

  ```
  <Minecraft config directory>/mmocpg/vault-config.json
  ```

  with contents like:

  ```json
  { "baseUrl": "https://your-vault-domain.example", "useNamespacedCommands": false }
  ```

  The mod writes this file itself with the defaults shown above the first time it starts, so you can just open it and edit the fields instead of creating it from scratch. Edits to the file take effect on the next launch.

Use an `https://` address for any vault that isn't on your own machine — the vault itself doesn't do TLS, so a public instance sits behind a reverse proxy that does (see [Self-Hosting](Self-Hosting)).

`useNamespacedCommands` controls whether claim/import commands are sent as `give`/`item` (the default, `false`) or `minecraft:give`/`minecraft:item`. Leave it `false` unless your server needs the opt-in described in [Multiplayer and server-side caveats](#multiplayer-and-server-side-caveats) below.

## First-time setup: linking your account

1. In a Minecraft world, press **V** (or type `/vault`) to open the vault screen.
2. If you haven't linked yet, you'll land on the **Link** tab. Click **Link this game to your vault** — it shows you a short code. **Copy code** puts it on your clipboard, and **Open in browser** (after a confirmation prompt) opens the web dashboard for you.
3. Log into the web dashboard (Discord login) and enter that code where prompted. Codes expire after 10 minutes; if yours does, just start linking again. Starting a link is rate-limited (a handful of quick attempts, then one every 10 seconds), so don't mash the button.
4. Once confirmed, reopen the vault screen in Minecraft (press V again). You should now see the full tab set: **My Vault**, **Import**, **Checkout**, and **Shop**.

Linking only needs to happen once per Minecraft installation/profile — the mod saves its link in its config folder, not in any one world, so it carries across all your worlds.

## Using it in-game

### My Vault

A read-only list of everything currently in your vault: name (including material and enchantments, where they apply), tier, quantity, and whether it's stored, checked out, or locked. A **"What's a tier?"** button explains the 1–10 tier scale — every item's tier is what lets it move between games fairly, so a legendary weapon in one game doesn't become a trivial pickup in another. See [Economy](Economy) for the full tier/value model.

A **Locked** item is one the vault deliberately took out of circulation because it couldn't be sure what happened to it (see [Crashes and Locked items](#crashes-and-locked-items) below).

### Import

Sends items from your Minecraft inventory into the vault. Opening the tab scans your inventory and shows one row per stack, each with a checkbox — everything is selected by default, but you can deselect anything you'd rather keep in-world. Click **Send Selected** to import just what's checked. Stacks are sent one at a time, and the game stays responsive while they go.

> **Read this before clicking Send Selected.** For each stack, the mod first **removes it from your inventory** and checks that it's really gone, and only *then* asks the vault to accept it. The vault only accepts items in its catalog (currently 211 item types — tools, weapons, armor, and a set of materials and building blocks; well under everything Minecraft has), and only while you have free vault slots. **If the vault turns a stack down after it has been removed, that stack is lost**, and the status line says so ("…removed from your inventory, but the vault did not accept it… this item may be lost"). The tab does not yet tell you in advance which stacks the vault will accept, so **untick anything that isn't a tool, weapon, armor piece, or common material/block you actually want in the vault**, and check your free vault slots first. This is tracked in [issue #118](https://github.com/nate-griff/MMO-CPG/issues/118).
>
> The order is deliberate: removing first means a failure can only ever cost you an item, never duplicate one. If the mod can't confirm a stack left your inventory, it doesn't send anything to the vault for it.

### Checkout

Two things happen on this tab, depending on whether you already have an active checkout session:

- **No active session:** pick which vault items you want to bring into this world (checkboxes again, same pattern as Import — ineligible items are shown greyed out with the reason why), then **Start Checkout**. This calls the same session-creation flow the web dashboard uses — you don't need to visit the dashboard at all for a normal checkout.
- **Active session:** a **Claim** button appears. Clicking it spawns the session's items directly into your inventory via a server-side `/give`, then closes the checkout out on the vault side ("Claimed — vault session closed").

You can also start a checkout from the web dashboard and claim it in-game (or vice versa, for the parts of the flow that support it) — either way ends at the same Claim step. **Claim a dashboard-started checkout within about an hour:** if nothing in the game has claimed it by then, the vault treats it as abandoned and puts the items back in your vault as `Stored` (nothing is lost).

**If the game closes or crashes mid-claim.** The mod records that a claim is under way on disk, so after a restart the session shows a disabled **Claim in progress...** button instead of a fresh **Claim** — so it doesn't re-send the `/give`s and hand you the items twice (with the exceptions listed under [Known limitations](#known-limitations)). If the items were given but the vault wasn't told, you'll see **Retry closing session** instead; press it to finish telling the vault. Its outcomes:

- **Claimed — vault session closed** — done.
- **Nothing to retry — already closed** — the vault had already closed the session on its own (for example, it hadn't heard from the game for a while). Nothing more to do.
- **Session no longer exists** — the vault has no record of that session any more (for example, its database was reset). Nothing more to do.
- Any other error (a network problem, a vault restart) leaves the button in place so you can try again.

Don't leave a **Retry closing session** button sitting unresolved for a long time across game restarts — see [Known limitations](#known-limitations).

### Shop

Buy and sell an allowlisted set of resources for vault coins. The default list is about 160 resources — ores and ingots, crops and food, mob drops, common building blocks, and a set of rare items — priced from a table the maintainer tuned (see [Economy](Economy)). A vault operator can retune every price and the list itself from the [Admin Dashboard](Admin-Dashboard).

- A quantity toggle (**x1 / x16 / x64**) applies to every Buy/Sell button on the list.
- **Sell from Inventory** sells matching items straight out of your current inventory, without a separate Import step first. As with Import, the mod removes the items from your inventory first and then asks the vault to credit you, so if that vault call fails you can lose the items without being paid — see [Known limitations](#known-limitations).
- The listing scrolls (mouse wheel) if there are more resources than fit on screen at once.
- Buying needs a free vault slot for each new stack, and enough coins; selling needs the item to be in your vault (or, in Inventory mode, in your inventory).

### Your coin balance

Shown in the bottom-right corner during normal gameplay — no need to open the vault screen just to check your balance. It updates on its own every few seconds, so a purchase made from the web dashboard shows up here too, not just trades made in-game.

## Multiplayer and server-side caveats

Phase 1 is a **client mod only** — there's no separate server-side plugin to install. That means:

- **Singleplayer just works.** The mod talks to the vault directly from your world.
- **A hosted/dedicated server also works today**, as long as you (or whoever's playing) has the right in-game permission — see below.
- Claiming items and removing imported items are done via server-authoritative commands (`give`, `item`) issued through your own client connection — this requires **permission level 2** (cheats enabled in singleplayer, or `op` level 2+ on a server). Without it, the mod's requests are silently ignored by the server and nothing happens — check your permission level first if items aren't appearing.
- **Vanilla singleplayer and vanilla dedicated servers use plain `give`/`item` by default**, and that's the setting to leave alone unless you know you need the exception below — an earlier version of this mod always sent a `minecraft:`-namespaced form and that actually broke vanilla outright (vanilla never registers a `minecraft:give`/`minecraft:item` alias for anything), so don't turn this on speculatively.
- **If your server is Bukkit-family (Paper/Spigot) and runs a plugin that shadows `/give` or `/item`** (EssentialsX being the common case), set `"useNamespacedCommands": true` in `vault-config.json` (see [Pointing it at a non-default vault](#pointing-it-at-a-non-default-vault) above) — Bukkit-family servers register every vanilla command under both its bare name and a `minecraft:`-prefixed fallback specifically to resolve that kind of collision, so the namespaced form reaches vanilla's `give`/`item` even when a plugin has taken over the bare name. If you're seeing "unknown item" or "unknown command" errors on a plugin-heavy server, this is the first thing to check with your server admin.
- **Trust model:** because Phase 1 is purely client-driven, nothing stops a player who has cheats/op on their own world from self-granting items before importing them. This is fine for a genuinely solo instance or a small group of people you trust — it is *not* yet hardened against a player trying to cheat a shared economy. [Roadmap](Roadmap) Phase 1.5 (a real server-side companion mod, replacing this mod's `give`/`item` command dispatch with a vault-validated protocol that needs no permission level at all) is what closes that gap; see [Decisions](Decisions) #17/#17a for the reasoning. Until then, treat any shared vault instance the same way you'd treat giving someone `op` on your server.

## Crashes and Locked items

While a claimed session is live, the mod checks in with the vault regularly. If the vault hears nothing for about **5 minutes**, it assumes the worst: the session is marked abandoned and its items become **Locked** — kept out of circulation rather than guessing and risking a duplicate. A vault restart doesn't count against you; for about 5 minutes after it starts, the vault gives live sessions a grace period before judging them silent.

A checkout that has *never checked in* from a game is different: after about an hour the vault assumes nothing was ever handed to a game, so it simply returns the items to `Stored`. (That assumption has one known hole — a claim interrupted in a session's first minute; see [Known limitations](#known-limitations).)

**There is no in-app way to unlock a Locked item yet.** Recovering one currently means the vault's operator fixing it directly in the database; the proper reconciliation design is still open (see [Decisions](Decisions) #C). If you're on someone else's vault, ask its operator.

## Known limitations

Phase 1 is a working, tested round trip, but these are real edges — worth knowing before you trust it with items you'd be upset to lose:

- **Import can destroy stacks the vault rejects.** See the warning under [Import](#import) and [issue #118](https://github.com/nate-griff/MMO-CPG/issues/118).
- **A failed vault call after removal loses the items.** Import and Sell from Inventory remove the items first, then call the vault. If the vault is unreachable at that moment (or the call is interrupted), the items are gone with no record on the vault side, and nothing retries it. Loss rather than duplication is the deliberate direction, but it is still loss. ([#104](https://github.com/nate-griff/MMO-CPG/issues/104))
- **Don't leave "Retry closing session" hanging.** The mod forgets a failed-close retry after 30 minutes. If you leave one unresolved that long and then restart the game while the session is still open, a plain **Claim** can reappear and re-send items you already received. Press Retry promptly. ([#116](https://github.com/nate-griff/MMO-CPG/issues/116))
- **A crash in the first minute of a fresh checkout can duplicate items.** If the game closes mid-claim within roughly a minute of the checkout starting, the vault hasn't yet seen a check-in from it, so an hour later it returns the items to your vault even though you already received them in-world. Until this is fixed, avoid force-closing the game during a claim, and if it happens, don't sell or re-check-out those items — tell your vault's operator. ([#119](https://github.com/nate-griff/MMO-CPG/issues/119))
- **Locked items need an operator** to release (above).
- **It isn't cheat-proof.** Beyond the trust model above, the mod's crash-recovery file lives on your own machine and can be edited by a player who knows what it is; a server-side vault check is what closes that ([Roadmap](Roadmap) Phase 1.5). ([#89](https://github.com/nate-griff/MMO-CPG/issues/89))

## Troubleshooting

- **"Failed to load..." / "vault API error" messages anywhere in the screen** — the mod can't reach your vault. Double check the vault is actually running and reachable at whatever address is set under **Vault Settings** (title screen) or `baseUrl` in `vault-config.json` (see [Pointing it at a non-default vault](#pointing-it-at-a-non-default-vault) above).
- **"Sent claim command... but nothing happened"** — almost always a permissions issue. See [Multiplayer and server-side caveats](#multiplayer-and-server-side-caveats).
- **"No active checkout"** on the Checkout tab — you don't have anything checked out yet. Either start one right there in the tab, or from the web dashboard.
- **An item didn't import** — the vault only accepts items in its catalog, and only while you have free vault slots. The Import tab's status line tells you why a given stack was refused — but note that by then the stack has already left your inventory (see the warning under [Import](#import)).
- **The Claim button says "Claim in progress..." and won't click** — the game closed or crashed during a claim, and the mod is protecting you from claiming twice. See [Checkout](#checkout).
- **A "Retry closing session" button won't go away** — press it. If the vault answers "Nothing to retry" or "Session no longer exists", it's finished; if it's a network error, check the vault is reachable and try again.
- **The vault refuses to start after an upgrade** (operators) — see the upgrade notes on [Self-Hosting](Self-Hosting#upgrading).

## Related pages

- [Games](Games) — where Minecraft sits among all candidate adapters, and the citizenship-tier criteria it's measured against.
- [Roadmap](Roadmap) — Phase 1, Phase 1.5, and Phase 1.6 scope, including what server-side hardening will eventually add.
- [Economy](Economy) — how tier, value, and the resource shop actually work under the hood.
- [Architecture](Architecture) — the vault's own API, self-hosting model, and the canonical item schema every adapter (this one included) translates into and out of.
- [Self-Hosting](Self-Hosting) — running your own vault: setup, Discord login, exposing it safely, upgrading.
- [Admin Dashboard](Admin-Dashboard) — how a vault operator retunes the item catalog, shop prices, and vault-slot economy.
