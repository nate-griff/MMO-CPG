# Running the mod on a Minecraft server

With the mod on a dedicated Fabric server, the server moves items to and from the vault, not each player's game. Players need no operator rights, and the vault trusts the server's account of what they carry. Singleplayer worlds, and servers without the mod, work as before.

## What you need

- A dedicated Fabric server on the Minecraft version the mod is built for, with Fabric API and the mod's jar in `mods/`. It is the same jar players install.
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
4. **Each player links once.** They open the vault screen (V), choose **Link** and enter the code on the vault's dashboard, which shows the server's name and their Minecraft name before they approve. A link ends after 90 days without use.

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

## What players will notice

- From the inventory, the shop buys whole stacks only. The button shows how many.
- A checkout cannot be cancelled in the game. Claiming it closes it, and what does not fit goes back to the vault. Unclaimed, it goes back after about an hour.
- When the server has not answered in 30 seconds, the screen says that the action may still go through, and offers **Check again** instead of repeating it.
