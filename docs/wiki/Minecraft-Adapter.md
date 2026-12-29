# Minecraft Adapter

The Minecraft adapter is a [Fabric](https://fabricmc.net/) mod that lets you push items from your Minecraft world into your vault and pull them back out, entirely from in-game — no web dashboard required for day-to-day use. It's the [Roadmap](Roadmap) Phase 1 anchor-game adapter: the first proof that the vault's canonical item schema holds up against a real game.

See [Games](Games) for where Minecraft stands against the citizenship-tier framework, and [Roadmap](Roadmap)'s Phase 1 / Phase 1.5 / Phase 1.6 entries for what's implemented now versus what's planned next.

## What it does

- **Link** your Minecraft session to your vault account (Discord login via the web dashboard).
- **Import** items from your inventory into the vault.
- **Check out** vault items and **claim** them back into a Minecraft world — the same item, or a different world/session, whenever you want.
- **Buy and sell** an allowlisted set of resources through an in-game shop, for vault coins.
- See your coin balance at a glance, always, without opening any menu.

Everything happens in a single in-game screen. Open it with the **Open vault** button on your inventory screen (new in `v0.3.0`), the **V** key, or **`/vault`** in chat.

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
4. Launch Minecraft with the Fabric profile. Since `v0.2.0`, the same jar can also be installed on a dedicated server — see [Multiplayer and server-side caveats](#multiplayer-and-server-side-caveats) below.

The newest release is [v0.3.0](https://github.com/nate-griff/MMO-CPG/releases/tag/v0.3.0) (2026-12-29). A `v0.2.1` mod works with a `v0.3.0` vault. The new screens need a `v0.3.0` vault to show pictures of items waiting in the vault, and on a server, the `v0.3.0` mod on the server too. A dedicated server needs the same jar and Fabric API.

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

1. In a Minecraft world, press **V** (or use the **Open vault** button on your inventory, or type `/vault`) to open the vault screen.
2. If you haven't linked yet, you'll land on the **Link** tab. Click **Link this game to your vault** — it shows you a short code. **Copy code** puts it on your clipboard, and **Open in browser** (after a confirmation prompt) opens the web dashboard for you.
3. Log into the web dashboard (Discord login) and enter that code where prompted. Codes expire after 10 minutes; if yours does, just start linking again. Starting a link is rate-limited (a handful of quick attempts, then one every 10 seconds), so don't mash the button.
4. Once confirmed, reopen the vault screen in Minecraft (press V again). You should now see the full tab set: **My Vault**, **Import**, **Checkout**, **Shop** and **Link**.

Linking only needs to happen once per Minecraft installation/profile — the mod saves its link in its config folder, not in any one world, so it carries across all your worlds.

A link works only with the vault address it was made for, and lapses after 90 days unused; link again if it does. **Unlink all games** on the dashboard revokes every link. Don't unlink in the middle of a checkout, or its items can end up Locked until an admin returns them. The mod warns you if a vault on another machine uses `http://`, because your link would be sent unencrypted.

Since `v0.2.0`, the dashboard shows what you are linking before you confirm it, each link is for one game, **Linked servers** lists the game servers that can use your vault (each with **Remove**), and **Unlink all games** removes those too.

## Using it in-game

Since `v0.3.0` the screen is laid out like a chest: item pictures in a scrolling grid, a details box for the chosen item, your coin balance in the top right corner and a **?** help page. It has so far only been seen in screenshots from automated tests, not used by a person.

### My Vault

A read-only grid of everything currently in your vault. Choose an item to see its details: name (including material and enchantments, where they apply), tier, quantity, and whether it's stored, checked out, or locked. A **"What's a tier?"** button explains the 1–10 tier scale — every item's tier is what lets it move between games fairly, so a legendary weapon in one game doesn't become a trivial pickup in another. See [Economy](Economy) for the full tier/value model.

A **Locked** item is one the vault deliberately took out of circulation because it couldn't be sure what happened to it (see [Crashes and Locked items](#crashes-and-locked-items) below).

### Import

Sends items from your Minecraft inventory into the vault. Opening the tab scans your inventory and shows one slot per stack, which you can tick — everything is selected by default, but you can deselect anything you'd rather keep in-world. Click **Send Selected** to import just what's checked. Stacks are sent one at a time, and the game stays responsive while they go.

> The vault is asked what it will accept before anything is removed, and refused stacks stay in your inventory. A stack carrying something the vault does not store (a custom name, armor trim, contents and so on) is dimmed and left alone. Only damage and vanilla enchantments are kept.

### Checkout

Two things happen on this tab, depending on whether you already have an active checkout session:

- **No active session:** tick the vault items you want to bring into this world (same pattern as Import — ineligible items are dimmed, and hovering one shows why), then **Start Checkout**. This calls the same session-creation flow the web dashboard uses — you don't need to visit the dashboard at all for a normal checkout.
- **Active session:** a **Claim** button appears. Clicking it spawns the session's items directly into your inventory via a server-side `/give`, then closes the checkout out on the vault side ("Claimed — vault session closed").

Claim gives only what fits in your inventory. A stack too big even for an empty inventory is given in part, and the rest stays in your vault. Since `v0.2.0`, an item with an enchantment your game version does not have stays in your vault (the status line names it), and items can only be checked out into the game they came from. An item that is sent but does not show up within about 16 seconds is Locked until an admin returns or discards it.

You can also start a checkout from the web dashboard and claim it in-game (or vice versa, for the parts of the flow that support it) — either way ends at the same Claim step. **Claim a dashboard-started checkout within about an hour:** if nothing in the game has claimed it by then, the vault treats it as abandoned and puts the items back in your vault as `Stored` (nothing is lost).

**If the game closes or crashes mid-claim.** The mod records that a claim is under way on disk, so after a restart the session shows a disabled **Claim in progress...** button instead of a fresh **Claim** — so it doesn't re-send the `/give`s and hand you the items twice. Since `v0.2.0`, the mod also sends the final report itself once it can reach the vault again, even after the items were Locked. If the items were given but the vault wasn't told, you'll see **Retry closing session** instead; press it to finish telling the vault. Its outcomes:

- **Claimed — vault session closed** — done.
- **Nothing to retry — already closed** — the vault had already closed the session on its own (for example, it hadn't heard from the game for a while). Nothing more to do (if something is missing, ask a vault admin).
- **Session no longer exists** — the vault has no record of that session any more (for example, its database was reset). Nothing more to do.
- Any other error (a network problem, a vault restart) leaves the button in place so you can try again.

### Shop

Buy and sell an allowlisted set of resources for vault coins. The default list is about 160 resources — ores and ingots, crops and food, mob drops, common building blocks, and a set of rare items — priced from a table the maintainer tuned (see [Economy](Economy)). A vault operator can retune every price and the list itself from the [Admin Dashboard](Admin-Dashboard).

- Choose an item to see its details, with **Buy** and **Sell** buttons. A quantity toggle (**x1 / x16 / x64**) sets how many.
- **Vault** or **Inventory** says where **Sell** takes items from.
- **Sell inventory** sells the stacks in your inventory that the shop buys. It leaves worn armor, anything the shop does not buy, and any stack with a name, trim or other data the vault does not store. Since `v0.2.0`, it keeps enchanted stacks too, including from a single row's inventory sale.
- The grid scrolls (mouse wheel) if there are more resources than fit on screen at once.
- Buying needs a free vault slot for each new stack, and enough coins; selling needs the item to be in your vault (or, in Inventory mode, in your inventory). Since `v0.2.0`, a vault item can only be sold in the game it came from.

### Your coin balance

Shown in the bottom-right corner during normal gameplay and in the top right corner of the vault screen. It updates on its own every few seconds, so a purchase made from the web dashboard shows up here too, not just trades made in-game.

## Multiplayer and server-side caveats

You don't have to install anything on a server. Without the mod there:

- **Singleplayer just works.** The mod talks to the vault directly from your world.
- **A hosted/dedicated server without the mod also works**, as long as you (or whoever's playing) has the right in-game permission — see below. A server that runs the mod works differently; see [Playing on a server that runs the mod](#playing-on-a-server-that-runs-the-mod).
- Claiming items and removing imported items are done via server-authoritative commands (`give`, `item`) issued through your own client connection — this requires **permission level 2** (cheats enabled in singleplayer, or `op` level 2+ on a server). Without it, the mod's requests are silently ignored by the server and nothing happens — check your permission level first if items aren't appearing.
- **Vanilla singleplayer and vanilla dedicated servers use plain `give`/`item` by default**, and that's the setting to leave alone unless you know you need the exception below — an earlier version of this mod always sent a `minecraft:`-namespaced form and that actually broke vanilla outright (vanilla never registers a `minecraft:give`/`minecraft:item` alias for anything), so don't turn this on speculatively.
- **If your server is Bukkit-family (Paper/Spigot) and runs a plugin that shadows `/give` or `/item`** (EssentialsX being the common case), set `"useNamespacedCommands": true` in `vault-config.json` (see [Pointing it at a non-default vault](#pointing-it-at-a-non-default-vault) above) — Bukkit-family servers register every vanilla command under both its bare name and a `minecraft:`-prefixed fallback specifically to resolve that kind of collision, so the namespaced form reaches vanilla's `give`/`item` even when a plugin has taken over the bare name. If you're seeing "unknown item" or "unknown command" errors on a plugin-heavy server, this is the first thing to check with your server admin.
- **Trust model:** because this mode is purely client-driven, nothing stops a player who has cheats/op on their own world from self-granting items before importing them. This is fine for a genuinely solo instance or a small group of people you trust — it is *not* yet hardened against a player trying to cheat a shared economy. On a server that runs the mod (`v0.2.0` or newer), players need no `op`; see [Decisions](Decisions) #17/#17a for the reasoning. A vault still trusts imports and sales from any mod linked to it ([Decisions](Decisions) #24), including from a player's own world, so treat a shared vault the way you would treat giving someone `op`, and give accounts only to people you would trust with that.

### Playing on a server that runs the mod

New in `v0.2.0`. With the mod on a dedicated Fabric server, the server moves items to and from the vault instead of your game, and you need no operator rights. Singleplayer worlds, and servers without the mod, work as above. The person running the server follows the [server setup](https://github.com/nate-griff/MMO-CPG/blob/main/docs/minecraft-server.md), and the vault needs to be updated too.

- **Link once per server.** Open the vault screen, choose **Link** and enter the code on the dashboard, which shows the server's name and your Minecraft name before you approve. A link ends after 90 days without use.
- **Approve only servers you trust.** An approved server can do with your vault anything your own mod could, even while you are offline. You can remove it on the dashboard at any time.
- You still need the mod yourself. An older mod does not know the server can do the work and still needs operator rights there.
- From your inventory, the shop buys whole stacks only. Players in creative or spectator mode cannot import, claim or sell from their inventory.
- A checkout cannot be cancelled in the game. Claiming it closes it, and what does not fit goes back to the vault.
- If the server has not answered in 30 seconds, the screen says the action may still go through, and offers **Check again** instead of repeating it.
- Since `v0.3.0`, the server keeps a buy or sell the vault has not answered across a restart or crash. You are asked to **Check again**, so the trade happens once.
- A server operator can optionally let an idle server sleep with [lazymc](https://github.com/nate-griff/MMO-CPG/blob/main/docs/minecraft-server.md#optional-sleeping-when-nobody-is-on-lazymc). The mod does not need it.
- The server has to run in online mode, unless it sits behind a proxy that checks accounts.

## Crashes and Locked items

While a claimed session is live, the mod checks in with the vault regularly. If the vault hears nothing for about **5 minutes**, it assumes the worst: the session is marked abandoned and its items become **Locked** — kept out of circulation rather than guessing and risking a duplicate. A vault restart doesn't count against you; for about 5 minutes after it starts, the vault gives live sessions a grace period before judging them silent.

A checkout that has *never checked in* from a game is different: after about an hour the vault assumes nothing was ever handed to a game, so it simply returns the items to `Stored`.

Items are also Locked when the mod sends them into the game and never sees them arrive, and when it cannot confirm that an item you imported or sold really left your inventory (you died or left mid-check, or the totals do not add up); a held sale pays nothing. A vault admin returns or discards Locked items under **Locked items** on the admin site.

## Known limitations

Phase 1 is a working, tested round trip, but these are real edges — worth knowing before you trust it with items you'd be upset to lose:

- **A failed vault call can still lose items.** Import and **Sell inventory** remove the items first, then call the vault. Since `v0.2.0`, with both the mod and the vault updated, the mod retries without acting twice, and in a world it saves itself it keeps an unanswered import or sale on disk and sends it again. On a server you don't host, retries are brief and items can still be lost. ([#104](https://github.com/nate-griff/MMO-CPG/issues/104), [PR #133](https://github.com/nate-griff/MMO-CPG/pull/133))
- **Locked items need a vault admin** to release (above).
- **Only one inventory action runs at a time.** Import, selling from your inventory and Claim wait for each other.
- **Update every install.** A mod older than the claim step does not take part in the claim lock.
- **A crash or quit while an item is being removed can still lose that stack.**
- **A server trade saved just before a crash may never have reached the vault.** **Check again** then makes it at the current price.
- **Restoring a world or player backup** can bring back items that are in the vault by now.
- **Keep your `config/mmocpg` folder private**, as you would a password.
- **Not tried yet, as of `v0.3.0`:** a server with real Minecraft accounts, a vault over real HTTPS, several players at once, the new vault screen and inventory button used by a person, and the server-mode screens looked at by a person. Discord login and singleplayer claim were last tried by hand before `v0.1.2`.
- **It isn't cheat-proof.** A player can still cheat through their own client, as the trust model above describes, and a server that runs the mod does not change what a vault accepts from a player's own game. The vault lets only one game client claim a session ([#89](https://github.com/nate-griff/MMO-CPG/issues/89)), which stops a second game window giving the same items, but it still assumes an honest client.

The item custody rules list [other places where the code doesn't meet them yet](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-item-custody-rules-design.md#where-the-code-does-not-meet-these-yet).

## Troubleshooting

- **"Failed to load..." / "vault API error" messages anywhere in the screen** — the mod can't reach your vault. Double check the vault is actually running and reachable at whatever address is set under **Vault Settings** (title screen) or `baseUrl` in `vault-config.json` (see [Pointing it at a non-default vault](#pointing-it-at-a-non-default-vault) above).
- **"Sent claim command... but nothing happened"** — almost always a permissions issue. See [Multiplayer and server-side caveats](#multiplayer-and-server-side-caveats).
- **"No active checkout"** on the Checkout tab — you don't have anything checked out yet. Either start one right there in the tab, or from the web dashboard.
- **An item didn't import** — the vault only accepts items in its catalog, and only while you have free vault slots (since `v0.2.0`, a full vault still accepts items that add to a stack it already holds). The Import tab's status line tells you why a given stack was refused.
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
