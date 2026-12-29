#!/usr/bin/env python3
"""Puts UE4SS and the test mod into the game for one session on Linux (Proton), then takes them out again.

    python3 linux_ue4ss.py play --ue4ss UE4SS_v4.0.0.zip   install, wait for the game to close, remove
    python3 linux_ue4ss.py check                           is anything of ours left in the game folder?
    python3 linux_ue4ss.py remove                          take it out (after a power cut or a crash of this script)
    python3 linux_ue4ss.py crash                           kill the game, for the crash step of the test

UE4SS loads through dwmapi.dll beside the game. Left there it could also load into a BattlEye launch, so
`play` removes it when the game closes, and closes the game if BattlEye shows up. Not tried against the game.
"""
import argparse
import hashlib
import os
import re
import shutil
import signal
import sys
import time
import zipfile

import steam_paths

HERE = os.path.dirname(os.path.abspath(__file__))
RESULTS = os.path.join(HERE, 'results')
MOD = 'MmoCpgRemovalCheck'
MARKER = 'mmocpg-installed.txt'
GAME = re.compile(r'dunesandbox(-win64-shipping|_be)?\.exe', re.IGNORECASE)
BATTLEYE = re.compile(r'dunesandbox_be\.exe|beservice|(^|\s)-battleye(\s|$)', re.IGNORECASE)
QUIET = 20  # seconds without a game process before the session counts as over; the game can restart itself
SETTINGS = {
    'ConsoleEnabled': '0', 'GuiConsoleEnabled': '0', 'GuiConsoleVisible': '0',  # the windows are trouble under Wine
    'EnableHotReloadSystem': '0', 'bUseUObjectArrayCache': 'false',
}


def say(text):
    try:
        print(text, flush=True)
    except OSError:  # the terminal was closed; carry on and clean up
        pass


def processes():
    """(pid, command line) of every other process."""
    for name in os.listdir('/proc'):
        if not name.isdigit() or int(name) == os.getpid():
            continue
        try:
            with open(f'/proc/{name}/cmdline', 'rb') as f:
                yield int(name), f.read().replace(b'\0', b' ').decode('utf-8', 'replace').strip()
        except OSError:
            continue


def game_processes():
    return [pid for pid, line in processes() if GAME.search(line)]


def battleye_running():
    return any(BATTLEYE.search(line) for _, line in processes())


def kill_game():
    for pid in game_processes():
        try:
            os.kill(pid, signal.SIGKILL)
        except OSError:
            pass


def digest(path):
    with open(path, 'rb') as f:
        return hashlib.sha256(f.read()).hexdigest()


def paths(game):
    folder = steam_paths.win64(game)
    return os.path.join(folder, 'dwmapi.dll'), os.path.join(folder, 'ue4ss')


def leftovers(game):
    return [p for p in paths(game) if os.path.lexists(p)]


def ours(game):
    """The proxy hash we recorded, or None if the ue4ss folder is not one we made."""
    try:
        with open(os.path.join(paths(game)[1], MARKER), encoding='utf-8') as f:
            return f.read().strip()
    except OSError:
        return None


def remove(game):
    """True when nothing is left. Only deletes what `play` put there."""
    proxy, folder = paths(game)
    if not leftovers(game):
        return True
    if game_processes():
        say('The game is still running. Close it, then run: python3 linux_ue4ss.py remove')
        return False
    recorded = ours(game)
    if recorded is None:
        say('There is a UE4SS or dwmapi.dll in the game folder that this script did not put there. Not touched.')
        return False
    if os.path.lexists(proxy):
        if digest(proxy) != recorded:
            say(f'{proxy} is not the file this script copied. Not touched: check it yourself.')
            return False
        os.remove(proxy)
    keep(game)
    shutil.rmtree(folder)
    return not leftovers(game)


def keep(game):
    """Copy the two logs into results before they are lost."""
    stamp = time.strftime('%Y%m%d-%H%M%S')
    user = steam_paths.prefix_user()
    sources = {f'UE4SS-{stamp}.log': os.path.join(paths(game)[1], 'UE4SS.log')}
    if user:
        sources['mmocpg-dune-removal.log'] = os.path.join(user, 'AppData', 'Local', 'mmocpg-dune-removal.log')
    for name, source in sources.items():
        if os.path.isfile(source):
            os.makedirs(RESULTS, exist_ok=True)
            shutil.copyfile(source, os.path.join(RESULTS, name))


def configure(settings_file):
    try:
        with open(settings_file, encoding='utf-8-sig', errors='replace', newline='') as f:
            text = f.read()
    except OSError:
        return
    for key, value in SETTINGS.items():
        text = re.sub(rf'(?mi)^([ \t]*{key}[ \t]*=)[^\r\n]*', rf'\g<1> {value}', text)
    with open(settings_file, 'w', encoding='utf-8', newline='') as f:
        f.write(text)


def install(game, archive):
    proxy, folder = paths(game)
    if game_processes():
        raise SystemExit('The game is running. Close it first.')
    if leftovers(game):
        if ours(game) is None or not remove(game):
            raise SystemExit('Something is already in the game folder (another loader?). Nothing was changed.')
    with zipfile.ZipFile(archive) as z:
        names = [n for n in z.namelist() if not n.endswith('/')]
        wanted = [n for n in names if n == 'dwmapi.dll' or n.startswith('ue4ss/')]
        if 'dwmapi.dll' not in wanted or 'ue4ss/UE4SS.dll' not in wanted:
            raise SystemExit('That zip does not look like UE4SS 4.0: no dwmapi.dll and ue4ss/UE4SS.dll at its top.')
        if any('..' in n.split('/') or '\\' in n for n in wanted):
            raise SystemExit('The zip has an unsafe file name. Nothing was changed.')
        data = z.read('dwmapi.dll')
        # The marker goes in first and the proxy last, so a half-done install can always be removed.
        os.makedirs(folder)
        with open(os.path.join(folder, MARKER), 'w', encoding='utf-8') as f:
            f.write(hashlib.sha256(data).hexdigest() + '\n')
        for name in wanted:
            if name != 'dwmapi.dll':
                z.extract(name, os.path.dirname(proxy))
    mods = os.path.join(folder, 'Mods')
    os.makedirs(mods, exist_ok=True)
    for name in os.listdir(mods):
        # UE4SS ships its own mods; only the test mod should run. "shared" holds libraries, not a mod.
        if os.path.isdir(os.path.join(mods, name)) and name != 'shared':
            shutil.rmtree(os.path.join(mods, name))
    shutil.copytree(os.path.join(HERE, MOD), os.path.join(mods, MOD))
    with open(os.path.join(mods, MOD, 'enabled.txt'), 'w', encoding='utf-8'):
        pass
    with open(os.path.join(mods, 'mods.txt'), 'w', encoding='utf-8', newline='\r\n') as f:
        f.write(f'{MOD} : 1\n')
    configure(os.path.join(folder, 'UE4SS-settings.ini'))
    with open(proxy, 'wb') as f:
        f.write(data)


def wait_for_game(stopped, sleep=time.sleep):
    """Returns once the game has come and gone, or the user gave up before it started."""
    started, quiet = False, 0
    while quiet < QUIET:
        running = bool(game_processes())
        if running and battleye_running():
            say('BattlEye is running. Closing the game.')
            kill_game()
        if running and not started:
            say('The game is running. Leave this window open.')
        started = started or running
        if stopped() and not running:
            return
        quiet = quiet + 1 if started and not running else 0
        sleep(1)


def play(game, archive):
    interrupted = []

    def stop(*_):
        interrupted.append(True)
        say('Stopping. If the game is open, close it: the files are removed when it has gone.')

    for number in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
        signal.signal(number, stop)
    try:
        install(game, archive)
        say('Installed. In Steam set the launch options to:  WINEDLLOVERRIDES="dwmapi=n,b" %command%')
        say('Then press Play and choose "Dune without BattlEye".')
        wait_for_game(lambda: bool(interrupted))
    finally:
        finish(game)


def finish(game):
    if ours(game) is None and not leftovers(game):
        return
    if remove(game):
        say('Removed. No dwmapi.dll and no ue4ss folder are left in the game folder.')
    else:
        say('WARNING: files are still in the game folder. DO NOT start the game with BattlEye.')


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('command', choices=['play', 'check', 'remove', 'crash'])
    parser.add_argument('--ue4ss', help='the UE4SS 4.0 zip (play)')
    parser.add_argument('--game', help='the DuneAwakening folder, if it is not found on its own')
    args = parser.parse_args(argv)
    if args.command == 'crash':
        say(f'Killing {len(game_processes())} game processes.')
        kill_game()
        return 0
    game = args.game or steam_paths.game_dir()
    if not game or not os.path.isdir(steam_paths.win64(game)):
        raise SystemExit('The game folder was not found. Pass it with --game PATH.')
    if args.command == 'play':
        if not args.ue4ss:
            parser.error('play needs --ue4ss ZIP')
        play(game, args.ue4ss)
    elif args.command == 'remove':
        if remove(game):
            say('Nothing is left in the game folder.')
    else:
        left = leftovers(game)
        say('Left in the game folder: ' + ', '.join(left) if left else 'Clean: nothing is left in the game folder.')
    return 1 if leftovers(game) and args.command != 'play' else 0


if __name__ == '__main__':
    sys.exit(main())
