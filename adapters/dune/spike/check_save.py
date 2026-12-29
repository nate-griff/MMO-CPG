#!/usr/bin/env python3
"""Reads a Dune: Awakening single-player save and shows what changed. Never writes to the game's files.

    python3 check_save.py backup         copy the whole save folder first
    python3 check_save.py list           what is in the backpack
    python3 check_save.py pick ITEM_ID   the item the test mod removes
    python3 check_save.py snap NAME      remember the counts now
    python3 check_save.py compare A B    what changed between two snaps

On Linux the save is inside the game's Proton prefix (Steam app 1172710).

The save is game.db: a 4-byte version (1), a 4-byte size, then a zlib stream of a SQLite database.
This layout comes from community save tools and was not checked against the game by the author.
"""
import argparse
import glob
import json
import os
import shutil
import sqlite3
import struct
import sys
import tempfile
import time
import zlib

import steam_paths

HERE = os.path.dirname(os.path.abspath(__file__))
RESULTS = os.path.join(HERE, 'results')


def user_folder():
    user = steam_paths.prefix_user()
    if not user:
        raise SystemExit('No Proton prefix for the game. Start the game once, or pass --save PATH.')
    return user


def local_app_data():
    """The folder the game calls LOCALAPPDATA: set on Windows, inside the Proton prefix on Linux."""
    return os.environ.get('LOCALAPPDATA') or os.path.join(user_folder(), 'AppData', 'Local')


def item_file():
    return os.path.join(local_app_data(), 'mmocpg-dune-item.txt')


def find_save():
    roots = [
        os.path.join(local_app_data(), 'DuneSandbox', 'Saved', 'Cloud', 'PlayerClientStorage'),
        os.path.join(os.path.expanduser('~') if os.environ.get('LOCALAPPDATA') else user_folder(),
                     'Documents', 'DuneAwakening'),
    ]
    found = []
    for root in roots:
        found += glob.glob(os.path.join(glob.escape(root), '**', 'game.db'), recursive=True)
    if not found:
        raise SystemExit('No game.db found. Pass it with --save PATH.')
    return max(found, key=os.path.getmtime)


def unpack(path):
    """The SQLite bytes of a save. Retries, since the game rewrites the file while it runs."""
    problem = None
    for _ in range(5):
        try:
            with open(path, 'rb') as f:
                raw = f.read()
            version, size = struct.unpack('<II', raw[:8])
            if version != 1:
                raise SystemExit(f'Save version {version}, this script only knows 1. Nothing was read.')
            data = zlib.decompress(raw[8:])
            if len(data) == size and data.startswith(b'SQLite format 3\x00'):
                return data
            problem = 'the size or the database signature does not match'
        except (OSError, struct.error, zlib.error) as error:
            problem = error
        time.sleep(1)
    raise SystemExit(f'Could not read the save: {problem}')


def totals(rows):
    return {str(template): int(count) for template, count in rows}


def read_save(path):
    data = unpack(path)
    handle, temp = tempfile.mkstemp(suffix='.sqlite')
    try:
        with os.fdopen(handle, 'wb') as f:
            f.write(data)
        uri = 'file:' + temp.replace('\\', '/').replace('?', '%3f').replace('#', '%23') + '?mode=ro&immutable=1'
        db = sqlite3.connect(uri, uri=True)
        db.text_factory = lambda b: b.decode('utf-8', 'replace')
        try:
            tables = {row[0] for row in db.execute("select name from sqlite_master where type = 'table'")}
            missing = {'player_state', 'inventories', 'items'} - tables
            if missing:
                raise SystemExit(f'The save has no table {", ".join(sorted(missing))}. The layout changed.')
            characters = []
            query = 'select player_controller_id, player_pawn_id from player_state order by player_pawn_id'
            for controller, pawn in db.execute(query).fetchall():
                backpack = totals(db.execute(
                    'select i.template_id, sum(i.stack_size) from items i '
                    'join inventories v on v.id = i.inventory_id '
                    'where v.actor_id = ? and v.inventory_type = 0 group by i.template_id', (pawn,)))
                solari = None
                if 'player_virtual_currency_balances' in tables:
                    row = db.execute('select balance from player_virtual_currency_balances '
                                     'where player_controller_id = ? and currency_id = 0', (controller,)).fetchone()
                    solari = row[0] if row else None
                characters.append({'backpack': backpack, 'solari': solari})
            everything = totals(db.execute('select template_id, sum(stack_size) from items group by template_id'))
        except sqlite3.Error as error:
            raise SystemExit(f'Could not read the save: {error}')
        finally:
            db.close()
    finally:
        os.unlink(temp)
    return {'characters': characters, 'all': everything}


def picked():
    try:
        with open(item_file(), encoding='utf-8') as f:
            return f.read().strip()
    except OSError:
        return None


def snap_path(name):
    if not name.replace('-', '').replace('_', '').isalnum():
        raise SystemExit('Use letters, numbers, - or _ for a snap name.')
    return os.path.join(RESULTS, f'snap-{name}.json')


def stamp(seconds):
    return time.strftime('%Y-%m-%d %H:%M:%S', time.localtime(seconds))


def command_list(save):
    content = read_save(save)
    for number, character in enumerate(content['characters'], 1):
        print(f'Character {number}: Solari {character["solari"]}')
        for template, count in sorted(character['backpack'].items()):
            print(f'  {count:8d}  {template}')


def command_pick(save, template):
    if not template.replace('_', '').isalnum():
        raise SystemExit('An item id is letters, numbers and _ only.')
    held = [c['backpack'].get(template, 0) for c in read_save(save)['characters']]
    if not any(held):
        raise SystemExit(f'{template} is not in a backpack. Run "list" and copy an id from it.')
    with open(item_file(), 'w', encoding='utf-8') as f:
        f.write(template + '\n')
    print(f'The test item is {template}.')


def command_backup(save):
    target = os.path.join(RESULTS, time.strftime('backup-%Y%m%d-%H%M%S'))
    shutil.copytree(os.path.dirname(save), target)
    print(f'Copied the save folder to {target}')
    print('Keep it on this PC. Do not send it.')


def command_snap(save, name):
    path = snap_path(name)
    modified = os.path.getmtime(save)
    content = read_save(save)
    content.update(name=name, taken=time.time(), saved=modified, item=picked())
    os.makedirs(RESULTS, exist_ok=True)
    with open(path, 'w', encoding='utf-8') as f:
        json.dump(content, f, indent=1, sort_keys=True)
    print(f'Snap "{name}": save written {stamp(modified)}, {int(time.time() - modified)} s ago.')


def changes(before, after):
    return [(k, before.get(k, 0), after.get(k, 0))
            for k in sorted(set(before) | set(after)) if before.get(k, 0) != after.get(k, 0)]


def compare(a, b):
    lines = [f'{a["name"]} -> {b["name"]}',
             f'save written {stamp(a["saved"])} -> {stamp(b["saved"])}'
             + ('' if b['saved'] > a['saved'] else '  (NOT rewritten in between)')]
    item = b.get('item')
    for number in range(max(len(a['characters']), len(b['characters']))):
        first = a['characters'][number] if number < len(a['characters']) else {'backpack': {}, 'solari': None}
        second = b['characters'][number] if number < len(b['characters']) else {'backpack': {}, 'solari': None}
        lines.append(f'character {number + 1}:')
        if item:
            lines.append(f'  test item {item}: backpack {first["backpack"].get(item, 0)} -> '
                         f'{second["backpack"].get(item, 0)}')
        for template, x, y in changes(first['backpack'], second['backpack']):
            lines.append(f'  backpack {template}: {x} -> {y}')
        if first['solari'] != second['solari']:
            lines.append(f'  Solari: {first["solari"]} -> {second["solari"]}')
    if item:
        lines.append(f'test item in the whole save: {a["all"].get(item, 0)} -> {b["all"].get(item, 0)}')
    other = changes(a['all'], b['all'])
    lines.append(f'items changed anywhere in the save: {len(other)}')
    for template, x, y in other[:40]:
        lines.append(f'  {template}: {x} -> {y}')
    return '\n'.join(lines)


def command_compare(first, second):
    loaded = []
    for name in (first, second):
        try:
            with open(snap_path(name), encoding='utf-8') as f:
                loaded.append(json.load(f))
        except OSError:
            raise SystemExit(f'No snap called "{name}".')
    text = compare(*loaded)
    print(text)
    with open(os.path.join(RESULTS, f'compare-{first}-{second}.txt'), 'w', encoding='utf-8') as f:
        f.write(text + '\n')


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--save', help='path to game.db, if it is not found on its own')
    parser.add_argument('command', choices=['backup', 'list', 'pick', 'snap', 'compare'])
    parser.add_argument('names', nargs='*')
    args = parser.parse_args(argv)
    wanted = {'backup': 0, 'list': 0, 'pick': 1, 'snap': 1, 'compare': 2}[args.command]
    if len(args.names) != wanted:
        parser.error(f'{args.command} takes {wanted} name(s)')
    if args.command == 'compare':
        return command_compare(*args.names)
    save = args.save or find_save()
    commands = {'backup': command_backup, 'list': command_list, 'pick': command_pick, 'snap': command_snap}
    commands[args.command](save, *args.names)


if __name__ == '__main__':
    sys.exit(main())
