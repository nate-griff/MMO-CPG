"""Where Steam on Linux keeps Dune: Awakening (app 1172710): the game folder and its Proton prefix."""
import os
import re

APP = '1172710'


def steam_roots():
    home = os.path.expanduser('~')
    return [os.path.join(home, *parts) for parts in (
        ('.steam', 'steam'),
        ('.local', 'share', 'Steam'),
        ('.steam', 'debian-installation'),
        ('snap', 'steam', 'common', '.local', 'share', 'Steam'),
        ('.var', 'app', 'com.valvesoftware.Steam', '.local', 'share', 'Steam'),
    )]


def libraries():
    """Every Steam library: the usual install places and the extra ones they list."""
    found = []
    for root in steam_roots():
        paths = [root]
        try:
            with open(os.path.join(root, 'steamapps', 'libraryfolders.vdf'), encoding='utf-8', errors='replace') as f:
                paths += re.findall(r'"path"\s+"([^"]+)"', f.read())
        except OSError:
            pass
        for path in paths:
            if os.path.isdir(path) and os.path.realpath(path) not in found:
                found.append(os.path.realpath(path))
    return found


def game_dir():
    for library in libraries():
        path = os.path.join(library, 'steamapps', 'common', 'DuneAwakening')
        if os.path.isfile(os.path.join(win64(path), 'DuneSandbox-Win64-Shipping.exe')):
            return path
    return None


def win64(game):
    return os.path.join(game, 'DuneSandbox', 'Binaries', 'Win64')


def prefix_user():
    """The Windows user folder inside the game's Proton prefix, or None before the game has run."""
    found = []
    for library in libraries():
        path = os.path.join(library, 'steamapps', 'compatdata', APP, 'pfx', 'drive_c', 'users', 'steamuser')
        if os.path.isdir(os.path.join(path, 'AppData', 'Local')):
            found.append(path)
    return max(found, key=lambda p: os.path.getmtime(os.path.join(p, 'AppData', 'Local')), default=None)
