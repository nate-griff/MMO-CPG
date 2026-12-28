# Save checks (throwaway mod)

Task S of the [Stardew plan](https://github.com/nate-griff/MMO-CPG/pull/142). This branch is for testing only and is not meant to be merged.

The mod watches and logs. You sleep, quit to title and load by hand. It never talks to a vault.

**Use a throwaway farm.** After `spike start`, the mod writes two small entries into that farm's save, and they stay there after the mod is removed.

## Build and install

With the game closed, on the machine that has the game and SMAPI:

```sh
cd MMO-CPG
git fetch origin spike/stardew-save-checks
git switch spike/stardew-save-checks
dotnet build adapters/stardew/Spike
```

The build copies the mod into the game's `Mods/MmoCpgSpike` folder. If it cannot find the game, add `-p:GamePath="/path/to/Stardew Valley"`.

To remove it later, delete `Mods/MmoCpgSpike`.

## Run the checks

Type commands in the SMAPI console window, not in the game. Keep the game open from start to end.

1. Load a throwaway farm. Type `spike start`, then `spike ids`, then `spike mods`.
2. Sleep. In the morning the console shows the result of check 2.
3. Type `spike mark`. Without sleeping, exit to title.
4. Load the same farm. Checks 1a, 1b and 3a show.
5. Exit to title. Start a new farm with the same farmer and farm names. Check 3b shows. Exit without sleeping.
6. Type `spike report`.

Console output is also in `~/.config/StardewValley/ErrorLogs/SMAPI-latest.txt` until the game is next started. `spike report` keeps the results across restarts.

## What the results mean

| Check | PASS | FAIL |
|---|---|---|
| 1a: data written at `Saving` is in that save | The sell box and parcel can be written at `Saving` | Tasks 5 and 6 need another moment to write them |
| 1b: unsaved data is gone after quit to title | Quitting throws the day away, as the design assumes | Mid-day changes survive a quit, so the design's main assumption is wrong |
| 2: `Saved` fires after the file is written | Sales can be sent on `Saved` | A sale could be paid for a day that is not on disk. Tasks 5, 6 and 9 must change |
| 3a: one farm keeps its folder name | The folder name can identify a farm | It cannot be used as the farm id |
| 3b: two farms have different folder names | As above | Two farms could be mistaken for each other |
| 4: crop ids | The seven ids in the plan are right | The line names the crop and the id to use instead |
| 5: installed mods | Listed, with no pass or fail | |

`NOT RUN` means that step has not happened yet. A check that failed once stays failed until `spike reset`.

Check 2 only shows the file was written when `Saved` fired, not that it would survive a power cut.

Check 5 cannot tell whether a mod saves mid-day. On a clean test machine, expect only SMAPI's own mods, this one and the empty `MMO CPG` mod if it was built there.

## Starting again

If you restore a save copy, or the game closes or crashes during a save, type `spike reset` and begin at step 1. Otherwise old marks can show as false failures.

Record the answers in `adapters/stardew/SPIKE.md`, as the plan asks.
