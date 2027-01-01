"""deploy/sdlc-studio.service (HL-21) and the script that makes its account and database mean the same ones.
Run: python3 -m unittest discover -s tests"""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
UNIT = (ROOT / "deploy" / "sdlc-studio.service").read_text()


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
