"""The SQLite rule of CI (HL-20), run on a small git repo. Run: python3 -m unittest discover -s tests"""
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent.parent / "scripts" / "check-sqlite.py"


class CheckSqlite(unittest.TestCase):
    def setUp(self):
        self.repo = Path(tempfile.mkdtemp(prefix="check-sqlite-"))
        self.addCleanup(shutil.rmtree, self.repo, ignore_errors=True)
        subprocess.run(["git", "init", "--quiet", self.repo], check=True)
        self.file("scripts/sqlite-files.txt", "# allowed\nscripts/check-sqlite.py\nbin/backup\n")
        shutil.copy(SCRIPT, self.repo / "scripts")
        self.file("bin/backup", "#!/usr/bin/env python3\nimport sqlite3\n")

    def file(self, name, text):
        path = self.repo / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)

    def check(self):
        done = subprocess.run([self.repo / "scripts" / SCRIPT.name], capture_output=True, text=True)
        return done.returncode, done.stdout

    def test_listed_files_pass(self):
        self.assertEqual(self.check()[0], 0)

    def test_new_code_fails(self):
        for name, text in {
            "app/store.py": "from sqlite3 import connect\n",
            "bin/tool": "#!/usr/bin/env bash\nsqlite3 app.db 'select 1'\n",
            "src/main/java/Store.java": 'var c = DriverManager.getConnection("jdbc:sqlite:app.db");\n',
            "src/store.ts": 'import { DatabaseSync } from "node:sqlite";\n',
            "src/store.js": 'const Database = require("better-sqlite3");\n',
            "backend/pom.xml": "<artifactId>sqlite-jdbc</artifactId>\n",
            "frontend/package.json": '{"dependencies": {"@libsql/sqlite": "1.0.0"}}\n',
            "app/requirements-dev.txt": "aiosqlite==0.20\n",
        }.items():
            with self.subTest(name):
                self.file(name, text)
                code, out = self.check()
                self.assertEqual(code, 1)
                self.assertIn(f"{name}: uses SQLite", out)
                (self.repo / name).unlink()

    def test_the_word_in_a_comment_or_a_document_passes(self):
        self.file("src/Store.java", "// this was SQLite before\n")
        self.file("docs/old.md", "import sqlite3\n")
        self.assertEqual(self.check()[0], 0)

    def test_the_list_shrinks(self):
        self.file("bin/backup", "#!/usr/bin/env python3\n")
        self.assertIn("bin/backup: gone, or no longer uses SQLite", self.check()[1])
        (self.repo / "bin/backup").unlink()
        code, out = self.check()
        self.assertEqual(code, 1)
        self.assertIn("bin/backup: gone, or no longer uses SQLite", out)


if __name__ == "__main__":
    unittest.main()
