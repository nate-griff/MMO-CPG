"""Run with: python3 -m unittest test_linux  (made-up Steam folder, zip and processes; no game)"""
import contextlib
import io
import os
import tempfile
import unittest
import zipfile
from unittest import mock

import check_save
import linux_ue4ss
import steam_paths

SETTINGS = '[Debug]\r\nConsoleEnabled = 1\r\nGuiConsoleEnabled = 1\r\nGuiConsoleVisible = 1\r\n'


class LinuxTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)
        home = self.dir.name
        library = os.path.join(home, 'other-drive')
        root = os.path.join(home, '.local', 'share', 'Steam')
        os.makedirs(os.path.join(root, 'steamapps'))
        with open(os.path.join(root, 'steamapps', 'libraryfolders.vdf'), 'w') as f:
            f.write(f'"libraryfolders"\n{{\n "1"\n {{\n  "path"  "{library}"\n }}\n}}\n')
        self.game = os.path.join(library, 'steamapps', 'common', 'DuneAwakening')
        self.win64 = steam_paths.win64(self.game)
        os.makedirs(self.win64)
        open(os.path.join(self.win64, 'DuneSandbox-Win64-Shipping.exe'), 'w').close()
        self.local = os.path.join(library, 'steamapps', 'compatdata', '1172710', 'pfx', 'drive_c', 'users',
                                  'steamuser', 'AppData', 'Local')
        os.makedirs(self.local)
        self.zip = os.path.join(home, 'ue4ss.zip')
        with zipfile.ZipFile(self.zip, 'w') as z:
            z.writestr('dwmapi.dll', 'proxy')
            z.writestr('ue4ss/UE4SS.dll', 'loader')
            z.writestr('ue4ss/UE4SS-settings.ini', SETTINGS)
            z.writestr('ue4ss/Mods/CheatManagerEnablerMod/enabled.txt', '')
            z.writestr('ue4ss/Mods/shared/UEHelpers/UEHelpers.lua', '')
        self.running = []
        self.killed = []
        for patcher in (
                mock.patch.dict(os.environ, {'HOME': home}),
                mock.patch.object(linux_ue4ss, 'processes', lambda: list(self.running)),
                mock.patch.object(linux_ue4ss.os, 'kill', lambda pid, _: self.killed.append(pid)),
                mock.patch.object(linux_ue4ss, 'RESULTS', os.path.join(home, 'results'))):
            patcher.start()
            self.addCleanup(patcher.stop)
        os.environ.pop('LOCALAPPDATA', None)

    def quietly(self, fn, *args):
        with contextlib.redirect_stdout(io.StringIO()) as out:
            result = fn(*args)
        return result, out.getvalue()

    def test_finds_the_game_and_the_prefix_in_another_library(self):
        self.assertEqual(steam_paths.game_dir(), os.path.realpath(self.game))
        self.assertEqual(check_save.local_app_data(), os.path.realpath(self.local))

    def test_install_runs_only_the_test_mod_and_remove_leaves_nothing(self):
        linux_ue4ss.install(self.game, self.zip)
        mods = os.path.join(self.win64, 'ue4ss', 'Mods')
        self.assertEqual(sorted(os.listdir(mods)), ['MmoCpgRemovalCheck', 'mods.txt', 'shared'])
        self.assertTrue(os.path.exists(os.path.join(mods, 'MmoCpgRemovalCheck', 'enabled.txt')))
        with open(os.path.join(self.win64, 'ue4ss', 'UE4SS-settings.ini'), newline='') as f:
            self.assertIn('GuiConsoleEnabled = 0\r\n', f.read())
        removed, _ = self.quietly(linux_ue4ss.remove, self.game)
        self.assertTrue(removed)
        self.assertEqual(os.listdir(self.win64), ['DuneSandbox-Win64-Shipping.exe'])

    def test_leaves_another_loaders_files_alone(self):
        other = os.path.join(self.win64, 'dwmapi.dll')
        with open(other, 'w') as f:
            f.write('theirs')
        with self.assertRaises(SystemExit):
            self.quietly(linux_ue4ss.install, self.game, self.zip)
        removed, _ = self.quietly(linux_ue4ss.remove, self.game)
        self.assertFalse(removed)
        self.assertTrue(os.path.exists(other))

    def test_refuses_while_the_game_runs(self):
        linux_ue4ss.install(self.game, self.zip)
        self.running = [(5, r'Z:\games\DuneSandbox-Win64-Shipping.exe -nobattleye')]
        removed, text = self.quietly(linux_ue4ss.remove, self.game)
        self.assertFalse(removed)
        self.assertIn('still running', text)

    def test_removes_after_the_game_closes(self):
        seconds = []

        def sleep(_):
            seconds.append(1)
            self.running = [(5, 'DuneSandbox.exe -nobattleye')] if len(seconds) < 3 else []

        wait = linux_ue4ss.wait_for_game
        with mock.patch.object(linux_ue4ss, 'wait_for_game', lambda stopped: wait(stopped, sleep)), \
                mock.patch.object(linux_ue4ss.signal, 'signal'):
            _, text = self.quietly(linux_ue4ss.play, self.game, self.zip)
        self.assertGreaterEqual(len(seconds), linux_ue4ss.QUIET)
        self.assertIn('Removed.', text)
        self.assertEqual(linux_ue4ss.leftovers(self.game), [])

    def test_closes_the_game_when_battleye_shows_up(self):
        for line in ('Z:\\g\\DuneSandbox_BE.exe', 'DuneSandbox.exe -battleye'):
            self.killed.clear()
            self.running = [(7, line)]

            def sleep(_):
                self.running = []

            self.quietly(linux_ue4ss.wait_for_game, lambda: not self.running, sleep)
            self.assertEqual(self.killed, [7], line)
        self.assertIsNone(linux_ue4ss.BATTLEYE.search('DuneSandbox.exe -nobattleye'))

    def test_refuses_a_zip_of_another_shape(self):
        with zipfile.ZipFile(self.zip, 'w') as z:
            z.writestr('UE4SS.dll', 'old layout')
        with self.assertRaises(SystemExit):
            linux_ue4ss.install(self.game, self.zip)
        self.assertEqual(linux_ue4ss.leftovers(self.game), [])


if __name__ == '__main__':
    unittest.main()
