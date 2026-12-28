# Admin Dashboard

The admin dashboard is the operator-only web page for tuning a vault instance's economy and item catalog — vault-slot pricing, what the shop sells and for how much, and which items players can import — without a code change or a redeploy. It's for whoever runs the vault, not for players.

It lives on its own origin with its own Discord login, deliberately separate from the player dashboard, and it's **off unless you've set it up** (see [Self-Hosting](Self-Hosting#exposing-the-admin-surface)). The design and the reasons are in [Architecture](Architecture#admin-backend) and [Decisions](Decisions) #18. In `v0.1.2` the page manages **Minecraft** only. On `main` a **Game** picker chooses Minecraft or Stardew Valley for the shop listings and item catalog.

## Getting in

1. **Add your Discord user ID** to `ADMIN_DISCORD_IDS` in the vault's `.env` — comma-separated for more than one admin — and restart the vault (the list is read once at startup). It has to be your numeric Discord *user ID*, not your username: usernames can be released and re-claimed by someone else, IDs never are. To copy yours, turn on Developer Mode in Discord (Settings → Advanced), then right-click yourself and choose **Copy User ID**. Leaving the list empty disables admin access entirely.
2. **Open the admin address** — `ADMIN_BASE_URL`. On a default local install that's `http://localhost:8081`, published on the host's loopback interface only.
3. **Log in with Discord.** This is a separate login from the player dashboard: being logged into one doesn't log you into the other. If your ID isn't on the list you'll see "You don't have admin access."

## What's on the page

Three settings panels, all edited the same way: change values in place, add or remove rows, press **Save**.

### Economy config

The vault-slot economy. Every field must be filled in:

| Field | What it does | Default | Must be |
|---|---|---|---|
| Starting slots | Slots a new player begins with | 25 | at least 1 |
| Slots per band | Slots gained by one expansion purchase | 5 | at least 1 |
| Band base cost | Coins for the first expansion | 50 | at least 1 |
| Band growth percent | Each later expansion costs this much more than the last | 15 | 0 or more |
| Max slots | Hard ceiling on a vault's size | 1000 | at least Starting slots |

See [Economy](Economy) for how the cost curve plays out.

### Shop listings

What the resource shop sells and for how much: one row per resource, with a **Category**, **Subcategory**, **Sell price** (coins the player is paid) and **Buy price** (coins the player is charged). The page checks that every field is filled in with a valid number, and the vault checks the pricing rules when you save:

- neither price can be negative,
- the **buy price must be higher than the sell price** (otherwise selling then buying back would print coins), and
- on `main`, for each kind of item, **every game must charge more than any game pays**, so nobody can buy in one game and sell in another for a profit.

A listing needs a matching entry in the item catalog below (the same category and subcategory): that entry is how the vault knows which item in that game a purchase turns into.

### Item catalog

The list of the chosen game's items the vault accepts, and how each is categorized and tiered. Columns: **Native item ID** (like `minecraft:diamond`), **Category** (the box suggests categories already in use, but you can type a new one), **Subcategory**, **Base tier** (1 to 10), **Material**, **Element** (optional — unused by the Minecraft adapter), and **Max durability** (optional; a positive number).

This list is what makes import "governed": **an item that isn't in the catalog is refused by the vault**, so removing a row means players can no longer import that item. (Items already stored in a vault are untouched, and keep the tier they were given when they were imported.) Changing a base tier only affects items imported or bought afterwards. Each `(category, subcategory, material)` combination can appear only once.

## Locked items

Items the vault could not account for: the game stopped checking in, or an item was sent and never seen to arrive. On `main` this also covers an import or sale where the mod could not confirm that the item left the inventory (a held sale pays nothing), and the game that claimed a checkout can still settle its items with a late report, so wait before returning one if the player may still be offline. Check whether the player still has the item in game, then **Return to vault** or **Discard**. Returning an item the player still has creates a duplicate.

## Game servers

On `main`, newer than `v0.1.2`. This is where you add a Minecraft server that runs the mod, so that the server can move players' items ([server setup](https://github.com/nate-griff/MMO-CPG/blob/main/docs/minecraft-server.md)).

- A server you add can use the vault of every player who links to it, even while they are offline, and the vault believes what it reports. **Add only servers run by people you trust.**
- The secret is shown once. **Change secret** replaces it and keeps players linked.
- **Revoke** ends the server and every player's approval of it for good.

## Editing safely

- **Save replaces the whole list, all or nothing.** The entire panel is validated first — one bad row rejects the save and changes nothing — then swapped in a single step, so you can never end up half-saved.
- **Remove asks you to confirm, but Save can't be undone.** Once you save, the removed row is gone. There's no export or history yet, so before a big edit copy the current values somewhere.
- **A stale save is refused.** If the item catalog or shop listings (on `main`, the economy settings too) changed after you loaded them, nothing is saved; reload and make your changes again. Blank and duplicate rows are refused too. ([#112](https://github.com/nate-griff/MMO-CPG/issues/112))
- **Changes apply immediately** to new operations — a price you save is what the next player pays.
- **Upgrades respect your tuning.** When a new release changes the default catalog or prices, its migration only touches rows still at the old shipped defaults; see [Self-Hosting](Self-Hosting#upgrading).

## Related pages

- [Self-Hosting](Self-Hosting) — setting up and exposing the admin surface.
- [Economy](Economy) — the model behind the numbers you're editing.
- [Architecture](Architecture#admin-backend) — how the admin surface is built and secured.
- [Minecraft Adapter](Minecraft-Adapter) — the player-facing side of what you're configuring.
