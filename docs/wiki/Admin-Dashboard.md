# Admin Dashboard

The operator-only web page for a vault: prices, the item catalog, vault slots, Locked items, game servers and refused mods. It has its own address and Discord login, separate from the player dashboard, and is **off unless you set it up** ([Self-Hosting](Self-Hosting#exposing-the-admin-surface)).

## Getting in

1. **Add your Discord user ID** to `ADMIN_DISCORD_IDS` in `.env` (comma-separated for several) and restart the vault. Use the numeric ID, not the username. To copy it, turn on Developer Mode in Discord (Settings → Advanced), right-click yourself and choose **Copy User ID**. An empty list disables admin access.
2. **Open `ADMIN_BASE_URL`** (`http://localhost:8081` on a default local install).
3. **Log in with Discord.** If your ID is not listed you see "You don't have admin access."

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

See [Economy](Economy) for the cost curve.

### Shop listings

One row per resource: **Category**, **Subcategory**, **Sell price** (paid to the player) and **Buy price** (charged to the player). The vault refuses a save unless:

- neither price is negative,
- the buy price is higher than the sell price, and
- for each kind of item, every game charges more than any game pays, so nobody can trade between games for a profit.

A listing needs a catalog entry with the same category and subcategory, which tells the vault which item a purchase becomes.

### Item catalog

The game items the vault accepts: **Native item ID** (like `minecraft:diamond`), **Category**, **Subcategory**, **Base tier** (1 to 10), **Material**, **Element** (optional, unused by Minecraft) and **Max durability** (optional). Each category, subcategory and material combination appears only once.

**An item that is not in the catalog cannot be imported.** Items already in a vault are untouched and keep their tier; a new base tier applies only to later imports and purchases.

### Editing safely

- **Save replaces the whole list, all or nothing.** One bad row rejects the save.
- **Save can't be undone.** There is no export or history, so copy the current values before a big edit.
- **A stale save is refused.** If the data changed after you loaded it, reload and redo your changes.
- Changes apply immediately.
- Upgrades only change rows still at their old shipped defaults.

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
