# Dune: Awakening removal check (throwaway)

Not the adapter, and never merged. It answers two questions on a real PC:

1. Can a mod take an item out of the backpack in single player, and does that reach the save?
2. Does it stay off when the game runs with BattlEye?

**Nothing here has been run against the game.** The scripts were only tested against a made-up save and a stand-in for UE4SS. The function the mod calls (`RemoveItemAmountFromBackpackByTemplateId`) was only seen named in research probes of [WiseDragoon/Dune-Mods](https://github.com/WiseDragoon/Dune-Mods) (MIT), so it may be missing or behave differently. No game files or game code are included.

## You need

- A Windows PC with Dune: Awakening on Steam.
- Python 3 from python.org, not the Microsoft Store version (the Store one hides the files it writes from the game).
- [Dune Solo Mod Loader 1.0.1](https://github.com/BenOverBich/dune-solo-mod-loader/releases/tag/v1.0.1).

About the loader: it is a small third-party program from one author, and the author says Nexus's scanner quarantined it twice. Its source (commit `38bacea`) was read for this test: it copies UE4SS into the game, starts it with `-nobattleye`, removes it when the game closes, and closes the game if BattlEye starts. No network calls were found. The download may not be built from exactly that source, so run it only if you are comfortable with that.

## Steps

Stay in single player the whole time. Do not join a server while the mod is loaded.

**Set up**

1. On GitHub, switch to this branch, choose **Code > Download ZIP**, and unzip it. Open a terminal in `adapters\dune\spike`.
2. In Steam, turn off Steam Cloud for the game (Properties > General) for the length of the test.
3. With the game closed: `py check_save.py backup`
4. `py check_save.py list`, choose something cheap that you hold at least 10 of, then `py check_save.py pick ITEM_ID` using the id as printed.
5. Unzip the loader anywhere. Copy the `MmoCpgRemovalCheck` folder into its `Mods` folder. Start the loader, tick only `MmoCpgRemovalCheck`, press **Launch**.

**Removal**

6. Load your solo character (a throwaway one if you have it) and stand on foot. Wait 30 seconds, then `py check_save.py snap before`
7. Press **Ctrl+F7** (writes a report, changes nothing). Press **Ctrl+F8** once (removes 1). Look in your backpack: did the count drop by 1?
8. Wait 30 seconds, then `py check_save.py snap after` and `py check_save.py compare before after`

**Restart**

9. Quit to desktop and wait for the loader to say UE4SS was removed. Launch again, load, wait 30 seconds, then `py check_save.py snap restart` and `py check_save.py compare before restart`

**Crash**

10. Press **Ctrl+F8** once, and straight away end `DuneSandbox-Win64-Shipping` in Task Manager. Launch again, load, wait 30 seconds, then `py check_save.py snap crash` and `py check_save.py compare restart crash`. The item coming back is a useful result, not a failure.

**BattlEye**

11. Close the game and the loader. In the game folder, look in `DuneSandbox\Binaries\Win64`: there must be **no** `dwmapi.dll` and **no** `ue4ss` folder. If either is there, open the loader, press **Clean up**, and look again. **Do not go on until both are gone.**
12. Note the time. Start the game from Steam the normal way, with BattlEye. At the main menu press **Ctrl+F7** and **Ctrl+F8**, then quit. The log below must have no new lines after that time.

Turn Steam Cloud back on when you are done.

## Send back

- `%LOCALAPPDATA%\mmocpg-dune-removal.log`
- the `compare-*.txt` files in `results`
- the newest `UE4SS-*.log` in the loader's `logs` folder
- what you saw in the backpack at steps 7, 9 and 10, and whether the loader launched at all

Do not send the `backup-*` folder or any `game.db`.

## If something goes wrong

To put the save back: close the game, then copy the files from `results\backup-...` over the save folder. The loader also keeps its own copies (**Restore a save**).

If the mod says it `refused`, or removal did nothing, that is a result too: send the logs. The report from Ctrl+F7 lists the other removal functions the game offers, which is what the next version would use.

## Tests (no game needed)

```
python3 -m unittest test_check_save
lua5.4 test_mod.lua
```
