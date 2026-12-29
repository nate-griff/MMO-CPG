# Stardew Adapter

A [SMAPI](https://smapi.io) mod that lets you sell crops from your farm for vault coins and buy crops with them. Coins cross between games; items do not. It is the [Roadmap](Roadmap) Phase 2 adapter.

**This is an early test build.** It first shipped in [v0.3.0](https://github.com/nate-griff/MMO-CPG/releases/tag/v0.3.0). Selling, buying and delivery have been tried by hand in the game, with the menu the new Vault tab replaced; much else has not. **Back up your saves before you use it.**

## What it does

- Sell normal quality parsnips, cauliflowers, potatoes, wheat, pumpkins, beets and carrots from a sell box. You are paid after you sleep.
- Buy those crops with coins. They arrive as a parcel after you sleep.

Prices are on the [Economy](Economy#stardew-valleys-default-table) page.

## Requirements

- Stardew Valley 1.6
- [SMAPI](https://smapi.io) 4.4.0 or newer
- A vault on `v0.2.1` or newer that you can sign in to ([Self-Hosting](Self-Hosting)). Unblocking a refused mod needs `v0.3.0`.
- Singleplayer only

## Installing

1. Install SMAPI.
2. If you built the mod from source before, remove that copy from the game's `Mods` folder first (`Mods/Mod` or `Mods/MmoCpg`), but keep its `config.json`.
3. Download `mmo-cpg-stardew-<version>.zip` from the [Releases page](https://github.com/nate-griff/MMO-CPG/releases) and unzip it into `Mods`, which gives `Mods/MmoCpg`.
4. Start the game through SMAPI once, then close it. This writes `Mods/MmoCpg/config.json`.
5. Set `VaultUrl` in that file to your vault's address, if it is not `http://localhost:8080`. If you kept an older `config.json`, put it back and set `Checker` to `false`.
6. Start the game, load a farm, press **F8** and link to your vault.

## The Vault tab

The mod adds a **Vault** tab to the game menu, just before Options. **F8** opens the menu on it. Your vault balance is in its corner, and **?** explains each page.

- **Link:** link to your vault once. The code has a copy button, and the tab shows it again until it is used or expires.
- **My items:** pick a stack of normal quality crops you carry and box it. It sells after you sleep; quit without sleeping and you keep it.
- **Sell box:** what is waiting to sell. A stack can be taken back until the game saves.
- **Shop:** pick an item and how many, and buy it into your vault.
- **Delivery:** order what is in your vault. It arrives as a parcel after you sleep, and you open it here.

`config.json` holds the vault address (`VaultUrl`), the menu key (`MenuKey`), extra mods to refuse (`RefuseBesideMods`) and a `Checker` for testers, which is off by default.

## Mods it will not work beside

The mod relies on quitting to undo the day, so it turns itself off beside mods that save during the day: Quick Save, QuickSave Automated, both editions of Multi Save Checkpoint, and Save Anywhere (including Redux). If you use another mod that saves during the day, add its id to `RefuseBesideMods`. A vault administrator can [unblock a listed mod](Admin-Dashboard#refused-stardew-valley-mods), at the players' risk.

## Not tried yet

- Spending coins across games: selling in one real game and buying in the other.
- The released zip. Earlier tries used a build from source.
- Quitting before sleep, or a crash, with a stack boxed or a delivery ordered.
- Opening a parcel with a full inventory.
- A co-op farm being refused.
- The Vault tab's final look. An earlier version of the tab has been seen in the game; the fixes to its shape, chest icon and item sizes have not.
- The link code's copy button.
- The mod beside any of the refused mods, and unblocking one.

## Known limitations

- **If the vault does not answer a buy, check your balance before you buy again,** or you may pay twice.
- Restoring a save can bring back items that were sold or sent to the vault since.
- The tab is built for the mouse. It has not been tried with a controller.
- A parcel opens only with the account that ordered it, on the computer that ordered it.
- A mod that saves during the day and is not on the list goes unnoticed.
- The vault believes what the mod reports, so give accounts only to people you would trust with that ([Decisions](Decisions) #24).

## Related pages

- [Games](Games) — where Stardew Valley sits among the adapters.
- [Economy](Economy) — coins, the shop and prices.
- [Self-Hosting](Self-Hosting) — running your own vault.
