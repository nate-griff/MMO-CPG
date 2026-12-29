# Stardew save checks: results

Task S of the [adapter plan](https://github.com/nate-griff/MMO-CPG/pull/142), run by hand on 2026-12-28 with Stardew Valley 1.6.15 (build 24356) and SMAPI 4.5.2 on Linux, singleplayer, on throwaway farms. The answers come from the SMAPI log of a throwaway mod on the `spike/stardew-save-checks` branch, which is not merged.

## Answers

- [x] **Save data written at `Saving` is on disk with that save, and gone after quit-to-title without saving.** Yes, both. The reloaded save held the mark written at `Saving`. A mark written during the day, then quit to title without sleeping, was in neither the loaded game nor the save file.
- [x] **`Saved` fires after the save file is written.** Yes. The file already held that day's mark when `Saved` fired. This does not show that the file would survive a power cut.
- [x] **`Constants.SaveFolderName` stays the same for one farm and differs between farms.** Yes. One farm read `mmocpg_458163030` before and after a quit to title, and the log of an earlier run of the game that day shows the same name. A second farm, whose farm name differed from the first only by a hyphen, got `mmocpg_458164675`, so only the number told the two folders apart.
- [x] **Qualified ids of the v1 crops.** All as expected: parsnip `(O)24`, cauliflower `(O)190`, potato `(O)192`, wheat `(O)262`, pumpkin `(O)276`, beet `(O)284`, carrot `(O)Carrot`.
- [x] **Which installed mods can save mid-day (the refuse list for PLAT-1).** Decided from research, not from a check in the game. The list is in [`Core/MidDaySaveMods.cs`](Core/MidDaySaveMods.cs), and players can add to it in `config.json`. The test machine had the check mod 0.0.1 and SMAPI's Console Commands 4.5.2 and Save Backup 4.5.2. A mod cannot tell from inside whether another one saves mid-day, so a mod that is not on the list goes unnoticed.

## Also seen: a save when a farm is created

The game saves once when a farm is created, before the first day starts. SMAPI raises `SaveCreating` and `SaveCreated` for it, not `Saving` or `Saved`. The player has done nothing yet, so there is nothing for the sell box or a parcel to lose or copy.

## Effect on the plan

The results match what Tasks 5, 6 and 9 assume, so none of them needs a correction. The design's line about when the game saves now mentions the save at farm creation.
