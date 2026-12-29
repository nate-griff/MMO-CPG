# Dune: Awakening removal check (throwaway, Ubuntu)

Not the adapter, and never merged. It answers two questions on a real PC:

1. Can a mod take an item out of the backpack in single player, and does that reach the save?
2. Does it stay off when the game runs with BattlEye?

## What is untested

**None of this has been run against the game or under Proton.** The scripts were tested against a made-up save, Steam folder and zip, and a stand-in for UE4SS. In particular:

- **UE4SS 4.0.0 under Proton.** The public Linux mods for this game used an older UE4SS build (3.0.1) with GE-Proton. It may crash at start or never load.
- **The removal call.** `RemoveItemAmountFromBackpackByTemplateId` was only seen named in research probes of [WiseDragoon/Dune-Mods](https://github.com/WiseDragoon/Dune-Mods) (MIT). It may be missing or behave differently.
- **Spotting the game and BattlEye** from Linux process names, and the Ctrl+F7 / Ctrl+F8 keys under Proton.

No game files or game code are included.

## You need

- Dune: Awakening on Steam, started at least once on this PC (that creates its Proton prefix).
- Python 3 (Ubuntu has it).
- The UE4SS **v4.0.0** zip from [its releases page](https://github.com/UE4SS-RE/RE-UE4SS/releases): the normal zip, not the `zDEV` one.

UE4SS loads through a `dwmapi.dll` beside the game, and left there it could also load into a BattlEye launch. So `linux_ue4ss.py play` puts it in, waits for the game to close, takes it out and checks that it is gone. It also closes the game if it sees BattlEye.

## Steps

Stay in single player the whole time. Do not join a server while this is installed.

**Set up**

1. Get this branch and open a terminal in it:
   `git clone --depth 1 -b spike/dune-removal-check https://github.com/nate-griff/MMO-CPG && cd MMO-CPG/adapters/dune/spike`
2. In Steam, open the game's Properties > General: turn Steam Cloud off for the test, and set the launch options to
   `WINEDLLOVERRIDES="dwmapi=n,b" %command%`
   Do **not** add `-nobattleye` there. Steam's own "without BattlEye" choice adds it, and adding it by hand would put it on a BattlEye launch too.
3. With the game closed: `python3 check_save.py backup`
4. `python3 check_save.py list`, choose something cheap that you hold at least 10 of, then `python3 check_save.py pick ITEM_ID` using the id as printed.

**Removal**

5. `python3 linux_ue4ss.py play --ue4ss ~/Downloads/UE4SS_v4.0.0.zip` (use your zip's name). Leave this window open.
6. Press Play in Steam and choose **Dune without BattlEye**. If Steam does not ask, reset the launch choice in the game's Properties. Load your solo character (a throwaway one if you have it), stand on foot and wait 30 seconds.
7. In a second terminal, in the same folder: `python3 check_save.py snap before`
8. In game press **Ctrl+F7** (writes a report, changes nothing), then **Ctrl+F8** once (removes 1). Did the backpack count drop by 1?
9. Wait 30 seconds: `python3 check_save.py snap after` and `python3 check_save.py compare before after`

**Restart**

10. Quit to desktop. The first window should end with `Removed.` (about 20 seconds). Run steps 5 and 6 again, wait 30 seconds, then `python3 check_save.py snap restart` and `python3 check_save.py compare before restart`

**Crash**

11. Press **Ctrl+F8** once, and straight away run `python3 linux_ue4ss.py crash` in the second terminal. Wait for `Removed.`, start again (steps 5 and 6), then `python3 check_save.py snap crash` and `python3 check_save.py compare restart crash`. The item coming back is a useful result, not a failure.

**BattlEye**

12. Close the game, wait for `Removed.`, then `python3 linux_ue4ss.py check`. It must say `Clean`. **Do not go on until it does.**
13. Note the time. Start the game from Steam **with** BattlEye. At the main menu press **Ctrl+F7** and **Ctrl+F8**, then quit. This file must have no new lines after that time: `steamapps/compatdata/1172710/pfx/drive_c/users/steamuser/AppData/Local/mmocpg-dune-removal.log`, in the Steam library that holds the game.

**When done:** clear the launch options and turn Steam Cloud back on.

## Send back

Everything in the `results` folder **except** `backup-*`:

- `compare-*.txt`
- `mmocpg-dune-removal.log` and `UE4SS-*.log` (copied there each time the files are removed)

Also say what you saw in the backpack at steps 8, 10 and 11, and your Proton version. Do not send the `backup-*` folder or any `game.db`.

## If something goes wrong

- **Power cut, or the first window was lost:** `python3 linux_ue4ss.py remove`, then `check`. Do this before any BattlEye launch.
- **Game folder or Steam not found:** pass `--game /path/to/DuneAwakening` to `linux_ue4ss.py`, or `--save /path/to/game.db` to `check_save.py`.
- **The game crashes at start:** that is a result. Send the `UE4SS-*.log`, and if you have GE-Proton, try once with it.
- **The mod says `refused`, or removal did nothing:** also a result. The Ctrl+F7 report lists the other removal functions the game offers, which is what the next version would use.
- **Put the save back:** close the game and copy the files from `results/backup-...` over the save folder.

## Tests (no game needed)

```
python3 -m unittest test_linux test_check_save
lua5.4 test_mod.lua
```
