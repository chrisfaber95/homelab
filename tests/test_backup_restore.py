"""homelab-backup (HL-3): make a backup, restore it into an empty folder and compare. The program runs as a separate
process with test settings; services are not touched. Run: python3 -m unittest discover -s tests"""
import json
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

PROGRAM = Path(__file__).resolve().parent.parent / "bin" / "homelab-backup"


class BackupAndRestore(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp(prefix="backup-test-"))
        self.addCleanup(shutil.rmtree, self.root, ignore_errors=True)
        self.data, self.backups, self.empty = self.root / "data", self.root / "backups", self.root / "restored"
        (self.data / "sub").mkdir(parents=True)
        self.empty.mkdir()
        self.list = self.root / "backup.list"
        self.list.write_text(f"# a comment\n{self.data}\n")

    def program(self, *args):
        return subprocess.run([sys.executable, PROGRAM, *args], capture_output=True, text=True, env={
            **os.environ, "BACKUP_LIST": str(self.list), "BACKUP_DIR": str(self.backups), "NO_SERVICES": "1",
            "BACKUP_STATUS": str(self.root / "status.json"), "RESTORE_ROOT": str(self.empty)})

    def status(self):
        return json.loads((self.root / "status.json").read_text())

    def test_files_come_back_the_same(self):
        (self.data / "plain.txt").write_text("text\n")
        (self.data / "sub" / "binary").write_bytes(bytes(range(256)) * 100)
        (self.data / "secret").write_text("s")
        (self.data / "secret").chmod(0o600)
        (self.data / "link").symlink_to("plain.txt")
        self.assertEqual(self.program("run").returncode, 0)
        done = self.program("restore", self.status()["file"], "--yes")
        self.assertEqual(done.returncode, 0, done.stderr)
        restored = self.empty / self.data.relative_to("/")
        for name in ("plain.txt", "sub/binary", "secret"):
            self.assertEqual((restored / name).read_bytes(), (self.data / name).read_bytes(), name)
        self.assertEqual((restored / "secret").stat().st_mode & 0o777, 0o600)
        self.assertEqual(os.readlink(restored / "link"), "plain.txt")
        self.assertIn("systemctl stop", done.stdout)
        self.assertIn("systemctl start", done.stdout)

    def test_open_database_is_whole(self):
        """A .db file is copied with SQLite itself, so rows that are still in its log file come along. Only the .db file
        is in the list: its log file must not be needed."""
        self.list.write_text(f"{self.data}/store.db\n")
        db = sqlite3.connect(self.data / "store.db")
        self.addCleanup(db.close)
        db.execute("PRAGMA journal_mode=WAL")
        db.execute("CREATE TABLE item (name TEXT)")
        db.execute("INSERT INTO item VALUES ('kept')")
        db.commit()
        self.program("run")
        self.program("restore", self.status()["file"], "--yes")
        restored = self.empty / self.data.relative_to("/") / "store.db"
        with sqlite3.connect(restored) as copy:
            self.assertEqual(copy.execute("SELECT name FROM item").fetchall(), [("kept",)])

    def test_missing_path_is_reported(self):
        self.list.write_text(f"{self.data}\n{self.root}/gone\n")
        self.assertEqual(self.program("run").returncode, 0)
        self.assertEqual(self.status()["missing"], [f"{self.root}/gone"])

    def test_only_the_owner_can_read_a_backup(self):
        self.program("run")
        self.assertEqual(self.backups.stat().st_mode & 0o777, 0o700)
        self.assertEqual((self.backups / self.status()["file"]).stat().st_mode & 0o777, 0o600)

    def test_failure_keeps_the_time_of_the_last_good_backup(self):
        self.program("run")
        good = self.status()["last_ok"]
        self.list.unlink()
        self.assertEqual(self.program("run").returncode, 1)
        self.assertFalse(self.status()["ok"])
        self.assertEqual(self.status()["last_ok"], good)


if __name__ == "__main__":
    unittest.main()
