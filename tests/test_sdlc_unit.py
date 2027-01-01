"""deploy/sdlc-studio.service (HL-21): the step before the start imports the old SQLite file only when there is one and the
release can do it, and a failing import keeps the app from starting.
Run: python3 -m unittest discover -s tests"""
import os
import re
import shlex
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
UNIT = (ROOT / "deploy" / "sdlc-studio.service").read_text()
IMPORTER = "backend/dist/legacy/import-sqlite.js"


class ImportBeforeTheStart(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.release = Path(folder.name)
        self.old_file = self.release / "old.db"
        self.node(0)

    def node(self, code):
        node = self.release / "node"
        node.write_text(f'#!/bin/sh\necho "$@" > "{self.release}/called"\nexit {code}\n')
        node.chmod(0o755)

    def prepare(self, importer, old_file):
        if importer:
            (self.release / IMPORTER).parent.mkdir(parents=True)
            (self.release / IMPORTER).touch()
        if old_file:
            self.old_file.touch()

    def start_pre(self):
        command = shlex.split(re.search(r"^ExecStartPre=(.*)$", UNIT, re.M)[1])
        env = {"PATH": f"{self.release}:{os.environ['PATH']}", "SDLC_DB_PATH": str(self.old_file)}
        code = subprocess.run(command, cwd=self.release, env=env).returncode
        called = self.release / "called"
        return code, called.read_text().split() if called.exists() else None

    def test_imports_the_old_file(self):
        self.prepare(importer=True, old_file=True)
        self.assertEqual(self.start_pre(), (0, [IMPORTER, str(self.old_file)]))

    def test_a_release_that_still_uses_sqlite_just_starts(self):
        self.prepare(importer=False, old_file=True)
        self.assertEqual(self.start_pre(), (0, None))

    def test_without_an_old_file_there_is_nothing_to_import(self):
        self.prepare(importer=True, old_file=False)
        self.assertEqual(self.start_pre(), (0, None))

    def test_a_failed_import_stops_the_start(self):
        self.prepare(importer=True, old_file=True)
        self.node(1)
        self.assertEqual(self.start_pre()[0], 1)


class TheUnit(unittest.TestCase):
    def test_runs_as_the_account_and_database_of_its_script(self):
        script = (ROOT / "scripts" / "34-sdlc-studio.sh").read_text()
        for name, setting in (("ACCOUNT", "User"), ("ACCOUNT", "Group"), ("DATABASE", "Environment=PGDATABASE"),
                              ("DATABASE", "Environment=PGUSER")):
            value = re.search(rf"^{name}=(\S+)", script, re.M)[1]
            self.assertIn(f"\n{setting}={value}\n", UNIT)

    def test_the_backup_has_the_database(self):
        self.assertIn("pg_dump: sdlc_studio", (ROOT / "config" / "backup.list").read_text().splitlines())


if __name__ == "__main__":
    unittest.main()
