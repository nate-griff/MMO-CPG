# Stardew Valley adapter

The [design](../../docs/superpowers/specs/2026-12-28-stardew-adapter-design.md) describes it. This is an early test build. Selling, buying and delivery have been tried by hand in the real game. Quitting before sleep, a crash, a full inventory and co-op have not been tried there.

| Folder | What it is |
|---|---|
| `Core/` | Vault client, rules and the adapter itself, with no game or SMAPI types |
| `Core.Tests/` | Tests for `Core`, against a fake vault and a fake game |
| `Mod/` | The SMAPI mod: connects `Core` to the game and draws the menus |

## Installing

You need Stardew Valley 1.6, [SMAPI](https://smapi.io) 4.4.0 or newer, and a vault on v0.2.1 or newer that you can sign in to ([running your own](../../vault-worker/README.md)). The mod works in singleplayer only.

1. Install SMAPI.
2. Download `mmo-cpg-stardew-<version>.zip` from the [Releases page](https://github.com/nate-griff/MMO-CPG/releases) and unzip it into the game's `Mods` folder, which gives `Mods/MmoCpg`. If you built the mod from source before, remove that copy first, keeping its `config.json` to put back.
3. Start the game through SMAPI once, then close it. This writes `Mods/MmoCpg/config.json`.
4. Set `VaultUrl` in that file to your vault's address, if it is not `http://localhost:8080`.
5. Start the game, load a farm, press F8 and link to your vault.

## Playing

The mod adds a Vault tab to the game menu, just before Options. F8 opens the menu on it. The tab has your vault balance in its corner, and a "?" that explains each page.

- **Link:** link to your vault once. The code has a copy button, and the tab shows it again until it is used or expires.
- **My items:** pick a stack of normal quality goods you carry and box it. It sells after you sleep; quit without sleeping and you keep it.
- **Sell box:** what is waiting to sell. A stack can be taken back until the game saves.
- **Shop:** choose a group (crops, fruit, forage, fish, animal goods, mining, building or seeds), pick an item and how many, and buy it into your vault. Some goods are only sold to you, never bought back ([what and why](../../docs/economy/stardew-shop.md)).
- **Delivery:** order what is in your vault. It arrives as a parcel after you sleep, and you open it here. A parcel opens only with the account that ordered it, on the computer that ordered it.

The tab is built for the mouse. It has not been tried with a controller.

`config.json` holds the vault address (`VaultUrl`), the menu key (`MenuKey`), `RefuseBesideMods`, a list of extra mod ids beside which the mod turns itself off, and `Checker`, which [testers](#checking-it-in-the-game) turn on.

The mod does not work beside mods that save during the day, because it relies on quitting to undo the day. It turns itself off beside Quick Save, QuickSave Automated, both editions of Multi Save Checkpoint, and Save Anywhere (including Redux). The ids are in [`Core/MidDaySaveMods.cs`](Core/MidDaySaveMods.cs). If you use another mod that saves during the day, add its id to `RefuseBesideMods`.

A vault administrator can unblock a listed mod on the vault's admin page, at the players' risk. The mod asks the vault at startup and every 60 seconds, and applies the answer when a farm loads. While the vault cannot be reached it keeps the last answer from that vault, and with none it refuses every listed mod. A vault cannot unblock what you added to `RefuseBesideMods`.

## Checking it in the game

The checker is off by default. Set `Checker` to `true` in `config.json` and restart the game, and the mod watches as you play and marks each check PASS, FAIL or NOT YET in `MmoCpg/checks/check-report.md` under the game's data folder (`~/.config/StardewValley` on Linux). The SMAPI log names the path. It only watches. Each row says how to try it, and all of them together are:

1. Link to the vault.
2. Sleep with a stack of crops in your inventory, then box it, quit to title, load the farm.
3. Box a stack and sleep.
4. Buy something, order a delivery, quit to title, load the farm.
5. Order again, sleep, open the parcel.

Judge by eye: that the menus and link code are readable, that a boxed stack taken back before sleeping returns once and leaves the box, that opening with a full inventory leaves the rest in the parcel, that a co-op farm is refused, and that your other mods cause no errors in the SMAPI console.

A FAIL stays until you delete the `checks` folder.

## The fake game

`Core.Tests/FakeGame.cs` stands in for Stardew Valley. It keeps a save the way the [save checks](SPIKE.md) found the game does, and can also crash during a save or save mid-day. It runs the adapter's code only, never the game's, so it cannot show how menus, inventory calls or other mods behave.

## Build and test

`Core` needs only the .NET 8 SDK:

```sh
dotnet test adapters/stardew
```

The contract tests run the adapter against a real vault, started on this machine for each test, and are skipped unless one is named. They need Node 22:

```sh
(cd vault-worker && npm ci)
MMO_VAULT_WORKER="$PWD/vault-worker" dotnet test adapters/stardew
```

`Mod` also needs the game's assemblies. Point `GamePath` at your game folder, or at a copy of the [StardewModders reference assemblies](https://github.com/StardewModders/mod-reference-assemblies), which is what CI does:

```sh
dotnet build adapters/stardew/Mod -p:GamePath=/path/to/game -p:EnableModDeploy=false -p:EnableModZip=false
```

A tagged release attaches the mod as `mmo-cpg-stardew-<version>.zip` ([installing](#installing)). To build the same zip yourself:

```sh
adapters/stardew/package.sh /path/to/game /path/to/output
```

No game, SMAPI or MonoGame files are committed, cached or published.

Licensed under [LGPL-3.0](LICENSE).
