"""Run with: python3 -m unittest test_check_save  (uses a made-up save, not a real one)"""
import contextlib
import io
import os
import sqlite3
import struct
import tempfile
import unittest
import zlib
from unittest import mock

import check_save


def write_save(path, backpack, chest=0, wal=False):
    handle, temp = tempfile.mkstemp()
    os.close(handle)
    db = sqlite3.connect(temp)
    db.executescript('''
        create table player_state (player_controller_id integer, player_pawn_id integer);
        create table inventories (id integer primary key, actor_id integer, inventory_type integer);
        create table items (id integer primary key, inventory_id integer, template_id text, stack_size integer);
        create table player_virtual_currency_balances (player_controller_id integer, currency_id integer, balance integer);
        insert into player_state values (1, 2);
        insert into inventories values (10, 2, 0), (11, 99, 4);
        insert into player_virtual_currency_balances values (1, 0, 500);
    ''')
    db.execute("insert into items (inventory_id, template_id, stack_size) values (10, 'CopperOre', ?)", (backpack,))
    db.execute("insert into items (inventory_id, template_id, stack_size) values (11, 'CopperOre', ?)", (chest,))
    db.commit()
    db.close()
    with open(temp, 'rb') as f:
        data = bytearray(f.read())
    os.unlink(temp)
    if wal:
        data[18] = data[19] = 2
    with open(path, 'wb') as f:
        f.write(struct.pack('<II', 1, len(data)) + zlib.compress(bytes(data)))


class CheckSaveTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)
        account = os.path.join(self.dir.name, 'DuneSandbox', 'Saved', 'Cloud', 'PlayerClientStorage', 'FLS_retail', '1')
        os.makedirs(account)
        self.save = os.path.join(account, 'game.db')
        for patcher in (mock.patch.dict(os.environ, {'LOCALAPPDATA': self.dir.name}),
                        mock.patch.object(check_save, 'RESULTS', os.path.join(self.dir.name, 'results'))):
            patcher.start()
            self.addCleanup(patcher.stop)

    def run_tool(self, *args):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            check_save.main(list(args))
        return out.getvalue()

    def test_reads_backpack_and_solari_apart_from_storage(self):
        write_save(self.save, 50, chest=7)
        content = check_save.read_save(self.save)
        self.assertEqual(content['characters'], [{'backpack': {'CopperOre': 50}, 'solari': 500}])
        self.assertEqual(content['all'], {'CopperOre': 57})

    def test_reads_a_database_marked_as_wal(self):
        write_save(self.save, 3, wal=True)
        self.assertEqual(check_save.read_save(self.save)['all'], {'CopperOre': 3})

    def test_compare_shows_one_removed(self):
        write_save(self.save, 50)
        self.run_tool('pick', 'CopperOre')
        self.run_tool('snap', 'before')
        write_save(self.save, 49)
        os.utime(self.save, (os.path.getmtime(self.save) + 20,) * 2)
        self.run_tool('snap', 'after')
        text = self.run_tool('compare', 'before', 'after')
        self.assertIn('test item CopperOre: backpack 50 -> 49', text)
        self.assertIn('test item in the whole save: 50 -> 49', text)
        self.assertNotIn('NOT rewritten', text)

    def test_save_is_left_untouched(self):
        write_save(self.save, 5)
        with open(self.save, 'rb') as f:
            before = f.read()
        for args in (['list'], ['pick', 'CopperOre'], ['snap', 'a'], ['backup']):
            self.run_tool(*args)
        with open(self.save, 'rb') as f:
            self.assertEqual(f.read(), before)

    def test_refuses_what_it_does_not_know(self):
        with open(self.save, 'wb') as f:
            f.write(struct.pack('<II', 2, 0))
        with self.assertRaises(SystemExit):
            check_save.read_save(self.save)
        write_save(self.save, 1)
        with self.assertRaises(SystemExit):
            self.run_tool('pick', 'NotHeld')
        with self.assertRaises(SystemExit):
            self.run_tool('snap', '../x')


if __name__ == '__main__':
    unittest.main()
