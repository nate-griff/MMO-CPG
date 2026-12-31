# Running the mod on a Minecraft server

With the mod on a dedicated Fabric server, the server moves items to and from the vault, not each player's game. Players need no operator rights, and the vault trusts the server's account of what they carry. Singleplayer worlds, and servers without the mod, work as before.

For players without the mod on the same server, run Paper with the [plugin](../adapters/paper/README.md) instead. It offers the mod's players the same screen.

## What you need

- A dedicated Fabric server on a [supported Minecraft version](../README.md#status) for your release of the mod, with Fabric API and the mod's jar in `mods/`. It is the same jar players install.
- `online-mode=true`. In offline mode anyone can join under any name, so the server refuses all vault actions (see `allowOfflineMode` below).
- A vault that knows game servers. Update the vault before the mod.
- Admin access to that vault.

## Setup

1. **Add the server.** On the vault's admin site, open **Game servers** and add it with the game `minecraft`. The name is what players see when they approve it. The secret is shown once.
2. **Create `config/mmocpg/server.json`** in the server's folder:
   ```json
   {
     "vaultUrl": "https://vault.example.com",
     "secret": "the secret from step 1"
   }
   ```
3. **Restart the server.** Its log says `This server offers the vault at ...`, or why it does not.
4. **Each player links once.** The vault lets in only the players on its admin site's **Players** tab, so approve them there first. They open the vault screen (V), choose **Link** and enter the code on the vault's dashboard, which shows the server's name and their Minecraft name before they approve. A link ends after 90 days without use.

| Setting | Default | Meaning |
|---|---|---|
| `vaultUrl` | required | The vault's address. Use `https://` unless the vault is on the same machine |
| `secret` | required | The server's credential. Anyone who has it can act as this server, so keep the file readable only by the server |
| `dashboardUrl` | `vaultUrl` | Where players enter the code, if the server reaches the vault at an address players cannot open |
| `allowOfflineMode` | `false` | Set to `true` only behind a proxy that checks accounts and forwards the real ones |

If the secret may have leaked, change it under **Game servers** (players stay linked) and update `server.json`. **Revoke** ends the server and every approval of it for good.

## Whom to trust

- An approved server can do anything to a player's vault that their own mod could, even while they are offline. Approve only servers you trust. A player can remove one on the dashboard at any time.
- The vault cannot check what a server or a player's own mod reports. Whoever hands out items on the server hands out items in the vault, so register only servers whose operators you trust with that.
- Players in creative or spectator mode cannot import, claim or sell from their inventory.
- Check [Minecraft's usage terms](https://github.com/nate-griff/MMO-CPG/issues/120) before you open a server to the public.

## Backups and crashes

- **Restoring a world or player backup can bring back items that are in the vault by now.** After a restore, compare what players carry with their vaults.
- The server keeps its open claims in `<world>/mmocpg/claims.json`, buys and sells the vault has not answered in `trades.json` beside it, and the rest in each player's data file. Keep them with the world. After a restart, a player with such a trade has to check it again before trading. If `claims.json` or `trades.json` is damaged, the server offers no vault until it is repaired or removed.
- After a crash, open imports and claims are settled when the player joins again. Where the server cannot tell whether an item arrived, the vault locks it, and an admin decides under **Locked items**.
- Minecraft saves chunks and players separately. A stack taken from a chest and imported just before a crash can be back in the chest afterwards.

## Optional: sleeping when nobody is on (lazymc)

The mod does not need this. Use it if you want an idle server to free its memory.

[lazymc](https://github.com/timvisee/lazymc) sits in front of the server, stops it when nobody is on and starts it again when a player joins. It was tested with the mod on Minecraft 26.2 (release 0.2.11 and its main branch of December 2026). It is a separate program under GPL-3.0 and is not part of this project.

Put `lazymc.toml` in the server's folder and run `lazymc start` there instead of starting the server yourself:

```toml
[public]
# What players connect to.
address = "0.0.0.0:25565"
# Shown in the server list until the server has run once. lazymc's own default is older than the game.
version = "26.4.1"
protocol = 779

[server]
# lazymc writes this address into server.properties.
address = "127.0.0.1:25566"
command = "java -Xmx2G -jar fabric-server-launch.jar nogui"
# Required. The default pauses the process instead of stopping it, see below.
freeze_process = false

[time]
# Seconds with nobody on before it stops.
sleep_after = 300
minimum_online_time = 300

[join]
methods = ["hold", "kick"]

[config]
version = "0.2.11"
```

Use your own server's start command. If you wrap it in a script, the script must end in `exec java ...`.

- **Set `freeze_process = false`.** With the default, a server that was paused for more than a minute is killed by its own watchdog as soon as a player wakes it. Setting `max-tick-time=-1` in `server.properties` prevents that, but a paused server keeps all its memory.
- A join that wakes the server waits on "connecting" until it is up. After 25 seconds the player is told to try again shortly. So is a player who joins while it is stopping.
- A claim that the vault has not heard about shows as locked while the server sleeps for more than five minutes. It settles when its player joins again.
- **Do not ban by IP inside Minecraft.** The server sees every player at `127.0.0.1`, so one IP ban would shut out everyone.
- Run one lazymc for each server, each with its own folder, public port and server port.

## What players will notice

- From the inventory, the shop buys whole stacks only. The button shows how many.
- A checkout cannot be cancelled in the game. Claiming it closes it, and what does not fit goes back to the vault. Unclaimed, it goes back after about an hour.
- When the server has not answered in 30 seconds, the screen says that the action may still go through, and offers **Check again** instead of repeating it.
