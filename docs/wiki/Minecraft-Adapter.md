# Minecraft Adapter

A [Fabric](https://fabricmc.net/) mod that moves items between your Minecraft world and your vault from inside the game. It covers [Roadmap](Roadmap) Phases 1 and 1.5.

With it you can link your game to a vault account, **import** items, **check out** and **claim** them into any of your worlds, **buy and sell** resources for coins, and see your coin balance on screen.

## Requirements

A release's jar works with one Minecraft minor version, so pick the release for yours. Its notes on the [Releases page](https://github.com/nate-griff/MMO-CPG/releases) say which.

| Mod release | Minecraft | Fabric Loader |
|---|---|---|
| `v0.4.2` | 26.4 (built and tested on 26.4.1) | 0.20.1 or newer |
| `v0.4.1` | 26.2 | 0.19.3 or newer |

You also need:

- Java **25 or newer**
- [Fabric API](https://modrinth.com/mod/fabric-api) for your Minecraft version
- A vault: your own ([Self-Hosting](Self-Hosting)) or one you have been approved on

## Installing

1. Install [Fabric Loader](https://fabricmc.net/use/) for your Minecraft version.
2. Put Fabric API and the `mmo-cpg-minecraft-*.jar` from the [Releases page](https://github.com/nate-griff/MMO-CPG/releases) in your `mods` folder.
3. Launch the Fabric profile.

Releases after `v0.4.1` come with a checksum file and a signed build record. [RELEASING.md](https://github.com/nate-griff/MMO-CPG/blob/main/RELEASING.md#checking-a-download) says how to check a download.

### Pointing it at your vault

The mod uses `http://localhost:8080` by default. To change it, either:

- click **Vault Settings** in the bottom-left of the title screen (takes effect immediately), or
- edit `<Minecraft config directory>/mmocpg/vault-config.json` (takes effect on next launch):

  ```json
  { "baseUrl": "https://your-vault-domain.example", "useNamespacedCommands": false }
  ```

Use `https://` for any vault that is not on your own machine. For `useNamespacedCommands`, see [server caveats](#multiplayer-and-server-side-caveats).

## Linking your account

1. In a world, open the vault screen: the **V** key, **`/vault`** in chat, or the **Open vault** button on your inventory.
2. On the **Link** tab click **Link this game to your vault**. **Copy code** or **Open in browser** takes you on.
3. Sign in to the web dashboard with Discord or a passkey and enter the code. It expires after 10 minutes, and repeated attempts are rate-limited. A new account has to be approved by the vault's administrator first ([Self-Hosting](Self-Hosting#accounts-and-signing-in)).
4. Reopen the vault screen to see **My Vault**, **Import**, **Checkout**, **Shop** and **Link**.

One link covers all your worlds. It works only with the vault address it was made for and lapses after 90 days unused. The dashboard's **Unlink all games** revokes every link. Don't unlink in the middle of a checkout, or its items can end up Locked.

## Using it

The screen is laid out like a chest: item pictures in a scrolling grid, a details box, your balance in the corner and a **?** help page. It has so far been seen only in screenshots from automated tests.

### My Vault

Everything in your vault, with name, tier, quantity and whether it is stored, checked out or locked. **What's a tier?** explains the 1–10 scale.

### Import

Opening the tab scans your inventory, one slot per stack, and ticks the stacks for you. Untick what you want to keep and click **Send Selected**. Worn equipment is never ticked for you, and **Select All** skips it; you can still tick it yourself.

> The vault is asked what it will accept before anything is removed, and refused stacks stay in your inventory. A stack carrying something the vault does not store (a custom name, armor trim, contents and so on) is dimmed and left alone. Only damage and vanilla enchantments are kept.

### Checkout

- **No active session:** tick vault items (dimmed ones show why on hover), then **Start Checkout**.
- **Active session:** **Claim** puts the items in your inventory and closes the session.

Good to know:

- Claim gives only what fits. A stack too big even for an empty inventory is given in part, and the rest stays in your vault.
- Items can only be checked out into the game they came from. An enchantment your game version lacks keeps that item in the vault.
- An item that is sent but does not show up within about 16 seconds is [Locked](#crashes-and-locked-items).
- You can start a checkout on the web dashboard and claim it in game. **Claim it within about an hour,** or the items go back to your vault.

**If the game crashes mid-claim,** the mod remembers, so it can't hand you the items twice: you see a disabled **Claim in progress...** button, and it sends the final report itself once it can reach the vault. If the items arrived but the vault was not told, press **Retry closing session**. "Nothing to retry" or "Session no longer exists" mean you are done; after any other error, try again.

If a claim gets no answer and you close the game, the next start returns the items to your vault.

### Shop

About 160 resources by default, at prices a [vault operator can change](Admin-Dashboard) ([Economy](Economy)).

- Choose an item, a quantity (**x1 / x16 / x64**), then **Buy** or **Sell**.
- **Vault** or **Inventory** says where **Sell** takes items from.
- **Sell inventory** sells every stack the shop buys. It keeps worn or enchanted items and stacks with a name, trim or other data.
- Buying needs coins and a free vault slot for each new stack.
- A vault item can only be sold in the game it came from.
- If the vault does not answer a buy, or a sale of vault items, pressing the button again checks on that trade instead of making a second one. It repeats the earlier quantity.
- There are [limits on how fast you can sell](Economy#selling-limits). Update the mod along with the vault: on a server without the server mod, an older mod loses a sale the vault refuses over a limit.

## Multiplayer and server-side caveats

You don't have to install anything on a server.

- **Singleplayer** just works.
- **A server without the mod** works too, if you have **permission level 2** (cheats on in singleplayer, `op` on a server). The mod moves items with `give` and `item` commands, and without permission nothing happens.
- **Paper or Spigot with a plugin that takes over `/give` or `/item`** (EssentialsX, for example): set `"useNamespacedCommands": true`. Leave it `false` otherwise, because vanilla has no `minecraft:give`.
- **Trust:** this mode is run by your own client, so anyone with cheats can give themselves items and import them. A vault trusts any mod linked to it, so give accounts only to people you would trust with `op` ([Decisions](Decisions) #24).

### Playing on a server that runs the mod

With the mod on a dedicated Fabric server, the server moves your items and you need no operator rights ([server setup](https://github.com/nate-griff/MMO-CPG/blob/main/docs/minecraft-server.md)).

- **Link once per server:** choose **Link** in the vault screen and enter the code on the dashboard, which shows the server's name and your Minecraft name.
- **Approve only servers you trust.** An approved server can do anything with your vault that your mod could, even while you are offline. You can remove it on the dashboard.
- You still need the mod yourself.
- From your inventory the shop buys whole stacks only. Creative and spectator players cannot import, claim or sell from their inventory.
- A checkout cannot be cancelled in game. Claiming closes it, and what does not fit goes back to the vault.
- If the server has not answered in 30 seconds, the screen offers **Check again**. An unanswered buy or sell survives a restart, so it happens once.
- The server must run in online mode, unless it is behind a proxy that checks accounts.
- It can optionally sleep when empty with [lazymc](https://github.com/nate-griff/MMO-CPG/blob/main/docs/minecraft-server.md#optional-sleeping-when-nobody-is-on-lazymc).

## Crashes and Locked items

A **Locked** item is one the vault has taken out of circulation because it can't be sure what happened to it. It happens when:

- a claimed session goes silent for about **5 minutes** (a vault restart does not count against you),
- an item was sent into the game and never seen to arrive, or
- an import or sale could not be confirmed to have left your inventory, for example because you died mid-check. A held sale pays nothing.

A vault admin returns or discards Locked items. A checkout that was never claimed is not locked; after about an hour its items simply return to your vault.

## Known limitations

- **A failed vault call can still lose items.** Import and selling from your inventory remove the items first. The mod retries safely, and in a world it saves itself it keeps unanswered ones and resends them. On a server you don't host, retries are brief.
- **A crash or quit while an item is being removed can lose that stack.**
- **An unanswered Shop trade from your own game is remembered only until you quit.** After a restart, check your balance before you buy or sell again.
- **A server trade saved just before a crash may never have reached the vault.** **Check again** then makes it at the current price.
- **Restoring a world or player backup** can bring back items that are in the vault by now.
- **One inventory action runs at a time:** import, selling from your inventory and Claim wait for each other.
- **Update every install.** A very old mod does not respect the lock that stops two game windows claiming the same session.
- **Keep your `config/mmocpg` folder private,** like a password.
- **It is not cheat-proof.** See the trust note above.
- **Not confirmed by hand yet:** the Minecraft 26.4 build (automated tests cover it), a server with real Minecraft accounts, several players at once, passkey sign-in with a real phone or password manager, and a person using the current screens or inventory button. Discord login and singleplayer claim were last tried by hand before `v0.1.2`.

The custody rules list [other places the code does not meet them yet](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-item-custody-rules-design.md#where-the-code-does-not-meet-these-yet).

## Troubleshooting

- **"Failed to load..." or "vault API error":** the mod can't reach your vault. Check it is running and the address is right.
- **Claim or import does nothing:** check your permission level ([above](#multiplayer-and-server-side-caveats)).
- **An item didn't import:** it must be in the vault's catalog and you need a free slot (unless it adds to an existing stack). The Import tab says why.
- **The vault won't start after an upgrade:** see [Self-Hosting](Self-Hosting#upgrading).
