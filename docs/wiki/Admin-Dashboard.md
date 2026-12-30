# Admin Dashboard

The operator-only web page for a vault: prices, the item catalog, vault slots, players, Locked items, game servers, refused mods, a log and backups. It has its own host name and sign-in, separate from the player dashboard.

## Getting in

1. **Name yourself** in the vault's settings ([Self-Hosting](Self-Hosting#addresses-and-settings)): your numeric Discord user ID in `ADMIN_DISCORD_IDS`, or your account ID in `ADMIN_PLAYER_IDS`. Several go comma-separated. To copy a Discord ID, turn on Developer Mode in Discord (Settings → Advanced), right-click yourself and choose **Copy User ID**.
2. **Open `ADMIN_BASE_URL`** (`http://127.0.0.1:8080` when trying it on one machine).
3. **Sign in** with Discord or a passkey.

The site has four tabs: **Vault** (settings, Locked items, game servers, refused mods), **Players**, **Log** and **Backup**.

## Settings

Three panels you edit in place and **Save**. A **Game** picker chooses Minecraft or Stardew Valley for shop listings and the item catalog.

### Economy config

| Field | What it does | Default | Must be |
|---|---|---|---|
| Starting slots | Slots a new player begins with | 25 | at least 1 |
| Slots per band | Slots gained by one expansion | 5 | at least 1 |
| Band base cost | Coins for the first expansion | 50 | at least 1 |
| Band growth percent | How much more each later expansion costs | 15 | 0 or more |
| Max slots | Ceiling on a vault's size | 1000 | at least Starting slots |
| Items a player can sell a minute | [Selling limit](Economy#selling-limits) | 2,000 | |
| Items a player can sell an hour | Selling limit | 10,000 | |
| Coins a player can earn selling an hour | Selling limit | 500,000 | not below the highest sell price |

See [Economy](Economy) for the cost curve.

### Shop listings

One row per resource: **Category**, **Subcategory**, **Sell price** (paid to the player) and **Buy price** (charged to the player). The vault refuses a save unless:

- neither price is negative,
- the buy price is higher than the sell price, and
- for each kind of item, every game charges more than any game pays, so nobody can trade between games for a profit, and
- no sell price is above the hourly coin limit.

A listing needs a catalog entry with the same category and subcategory, which tells the vault which item a purchase becomes.

### Item catalog

The game items the vault accepts: **Native item ID** (like `minecraft:diamond`), **Category**, **Subcategory**, **Base tier** (1 to 10), **Material**, **Element** (optional, unused by Minecraft) and **Max durability** (optional). Each category, subcategory and material combination appears only once.

Every game's catalog points into one shared list of item names. Saving adds new names to the list and refuses another spelling of a listed one.

**An item that is not in the catalog cannot be imported.** Items already in a vault are untouched and keep their tier; a new base tier applies only to later imports and purchases.

### Editing safely

- **Save replaces the whole list, all or nothing.** One bad row rejects the save.
- **Save can't be undone.** There is no export or history, so copy the current values before a big edit.
- **A stale save is refused.** If the data changed after you loaded it, reload and redo your changes.
- Changes apply immediately.
- Upgrades only change rows still at their old shipped defaults.

## Coin loops

A check that lists, for the saved prices, any way to make coins by buying goods and only crafting or smelting them, or to make more than a quarter over the cost through villager trades. It only knows the crafts and trades written into it, so finding nothing does not prove there is nothing ([method](https://github.com/nate-griff/MMO-CPG/blob/main/docs/economy/crop-pricing.md#coin-loops)).

## Locked items

Items the vault could not account for: a game stopped checking in, an item was sent and never seen to arrive, or an import or sale could not be confirmed to have left the inventory (a held sale pays nothing).

Check whether the player still has the item, then **Return to vault** or **Discard**. Returning an item the player still has duplicates it. If the player may still be offline, wait first: the game that claimed a checkout can settle its items with a late report.

## Game servers

Add a Minecraft server that runs the mod, so it can move players' items ([server setup](https://github.com/nate-griff/MMO-CPG/blob/main/docs/minecraft-server.md)).

- A server can use the vault of every player who links to it, even while they are offline, and the vault believes what it reports. **Add only servers run by people you trust.**
- The secret is shown once. **Change secret** replaces it and keeps players linked.
- **Revoke** ends the server and every player's approval of it for good.

## Refused Stardew Valley mods

The [Stardew mod](Stardew-Adapter) turns itself off beside mods that save during the day. This panel lists them with the reason, and lets you **Unblock** or **Block again**.

- **Unblocking is at your players' risk:** a mid-day save can leave a player with both an item and the coins for it.
- A change reaches each player the next time they load their farm. A game that cannot reach the vault keeps the last setting it got.
- This panel has not yet been viewed in a browser.

## Players

Only approved people can use a vault. **Waiting for approval** lists those who tried to sign in: **Approve** or **Dismiss** them. A passkey account's name is whatever its maker typed, so check its account ID with them first. You can also add someone by Discord ID.

- **Look** shows a player's vault, coin history and checkouts. Trades made before `v0.4.2` do not say what was traded.
- **Suspend** stops a player using the vault, on the dashboard and in games. Their items and coins are kept, and items already out in a game can still be handed back. **Lift suspension** lets them in again.
- **Remove** takes a player off the list. Neither changes their items or coins. Administrators cannot be removed or suspended here.

## Log

The latest 200 changes made on the admin site: when, who and what.

## Backup

Downloads the whole vault as one file, and restores one. Restoring replaces everything, asks you to type `replace` if the vault holds anything, downloads a copy of the current vault first, and asks for a sign-in from the last ten minutes. [Backups and restore](https://github.com/nate-griff/MMO-CPG/blob/main/docs/backups.md) says what a restore cannot undo.
