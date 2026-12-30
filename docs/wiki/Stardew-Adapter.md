# Stardew Adapter

A [SMAPI](https://smapi.io) mod that sells goods from your farm for vault coins and buys goods with them. Coins cross between games; items do not. It is [Roadmap](Roadmap) Phase 2.

**This is an early test build**, first shipped in [v0.3.0](https://github.com/nate-griff/MMO-CPG/releases/tag/v0.3.0). Selling, buying and delivery have been tried by hand in the game, with the menu the Vault tab replaced. **Back up your saves before you use it.**

## Requirements

- Stardew Valley 1.6 and [SMAPI](https://smapi.io) 4.4.0 or newer
- A vault on `v0.2.1` or newer that you can sign in to ([Self-Hosting](Self-Hosting)). Unblocking a refused mod needs `v0.3.0`, and the wider shop needs `v0.4.2`.
- Singleplayer only

## Installing

1. Install SMAPI.
2. If you built the mod from source before, remove that copy from the game's `Mods` folder (`Mods/Mod` or `Mods/MmoCpg`), but keep its `config.json`.
3. Download `mmo-cpg-stardew-<version>.zip` from the [Releases page](https://github.com/nate-griff/MMO-CPG/releases) and unzip it into `Mods`, which gives `Mods/MmoCpg`. Releases after `v0.4.1` come with a checksum file and a signed build record ([how to check a download](https://github.com/nate-griff/MMO-CPG/blob/main/RELEASING.md#checking-a-download)).
4. Start the game through SMAPI once, then close it. This writes `Mods/MmoCpg/config.json`.
5. Set `VaultUrl` in that file if your vault is not at `http://localhost:8080`. If you kept an older `config.json`, put it back and set `Checker` to `false`.
6. Start the game, load a farm, press **F8** and link to your vault.

## The Vault tab

The mod adds a **Vault** tab to the game menu, just before Options; **F8** opens it. Your balance is in the corner, and **?** explains each page.

- **Link:** link to your vault once. The code has a copy button.
- **My items:** box a stack of normal quality goods you carry. It sells after you sleep; quit without sleeping and you keep it.
- **Sell box:** what is waiting to sell. You can take a stack back until the game saves.
- **Shop:** browse by group (crops, fruit, forage, fish, animal goods, mining, building or seeds) and buy goods into your vault.
- **Delivery:** order what is in your vault. It arrives as a parcel after you sleep, and you open it here.

The shop lists 222 goods. Some, such as seeds and goods you can get for Stardew gold on a set schedule, are only sold to you and never bought back ([what and why](https://github.com/nate-griff/MMO-CPG/blob/main/docs/economy/stardew-shop.md)). See also [Economy](Economy#stardew-valleys-default-table).

`config.json` holds `VaultUrl`, the menu key (`MenuKey`), extra mods to refuse (`RefuseBesideMods`) and `Checker`, a test report that is off by default.

## Mods it will not work beside

The mod relies on quitting to undo the day, so it turns itself off beside mods that save during the day: Quick Save, QuickSave Automated, both editions of Multi Save Checkpoint, and Save Anywhere (including Redux). Add the id of any other such mod to `RefuseBesideMods`. A vault administrator can [unblock a listed mod](Admin-Dashboard#refused-stardew-valley-mods), at the players' risk.

## Known limitations

- **If the vault does not answer a buy, check your balance before buying again,** or you may pay twice.
- Restoring a save can bring back items that were sold or sent to the vault since.
- A parcel opens only with the account that ordered it, on the computer that ordered it.
- A mod that saves during the day and is not on the list goes unnoticed.
- The vault believes what the mod reports, so give accounts only to people you trust ([Decisions](Decisions) #24).

## Not tried yet

- The wider shop and its groups, in the game.
- Controller use: the tab is built for the mouse.
- Spending coins across games: selling in one real game and buying in the other.
- The released zip (earlier tries used a build from source).
- Quitting before sleep, or a crash, with a stack boxed or a delivery ordered.
- Opening a parcel with a full inventory, and a co-op farm being refused.
- The Vault tab's final look and its copy button.
- The mod beside any refused mod, and unblocking one.
