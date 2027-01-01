"""scripts/lib/old-files.sh: files from before PostgreSQL stay 30 days. Only what needs root is pretended.
Run: python3 -m unittest discover -s tests"""
import os
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

LIBRARY = Path(__file__).resolve().parent.parent / "scripts" / "lib" / "old-files.sh"


class KeepOldFiles(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.box = Path(folder.name)
        (self.box / "private/app").mkdir(parents=True)
        (self.box / "app").symlink_to("private/app")  # as DynamicUser= makes it
        self.file = self.box / "app/app.db"
        self.file.write_text("x")
        os.utime(self.file, (0, 0))

    def keep(self):
        script = f"""set -euo pipefail; source "{LIBRARY}"; TMPFILES_DIR="$1"
systemd-tmpfiles() {{ mkdir -p "{self.box}/old"; }}
keep_old_files app-old "$1/old" root "$1/app/app.db" "$1/app/app.db-wal" """
        return subprocess.run(["bash", "-c", script, "-", self.box], capture_output=True, text=True)

    def test_the_30_days_start_now_and_the_empty_folder_goes(self):
        done = self.keep()
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertLess(time.time() - (self.box / "old/app.db").stat().st_mtime, 60)
        self.assertIn(f"d {self.box}/old 0700 root root m:30d", (self.box / "homelab-app-old.conf").read_text())
        self.assertFalse((self.box / "app").is_symlink() or (self.box / "private/app").exists())


if __name__ == "__main__":
    unittest.main()
