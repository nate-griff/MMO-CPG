# Stardew Valley adapter

The [design](../../docs/superpowers/specs/2026-12-28-stardew-adapter-design.md) describes it. Nothing is playable yet.

| Folder | What it is |
|---|---|
| `Core/` | Vault client and rules, with no game or SMAPI types |
| `Core.Tests/` | Tests for `Core` |
| `Mod/` | The SMAPI mod, still empty |

## Build and test

`Core` needs only the .NET 8 SDK:

```sh
dotnet test adapters/stardew
```

`Mod` also needs the game's assemblies. Point `GamePath` at your game folder, or at a copy of the [StardewModders reference assemblies](https://github.com/StardewModders/mod-reference-assemblies), which is what CI does:

```sh
dotnet build adapters/stardew/Mod -p:GamePath=/path/to/game -p:EnableModDeploy=false -p:EnableModZip=false
```

No game, SMAPI or MonoGame files are committed, cached or published.

Licensed under [LGPL-3.0](LICENSE).
