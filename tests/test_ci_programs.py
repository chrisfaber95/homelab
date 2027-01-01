"""What CI checks (HL-13): programs are found by their first line, and the linter stops a name that doesn't exist.
Run: python3 -m unittest discover -s tests"""
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent


def listed(language, folder):
    done = subprocess.run([REPO / "scripts" / "list-programs.py", language, folder], capture_output=True, text=True, check=True)
    return done.stdout.split()


class ListPrograms(unittest.TestCase):
    def test_a_new_program_is_found_by_its_first_line(self):
        with tempfile.TemporaryDirectory() as folder:
            subprocess.run(["git", "init", "--quiet", folder], check=True)
            for name, first in {"tool": "#!/usr/bin/env python3", "old-tool": "#!/usr/bin/python3 -I", "part.py": "x = 1",
                                "run": "#!/usr/bin/env bash", "start.build": "#!/bin/sh", "lib.sh": "# shellcheck shell=bash",
                                "notes.md": "how to run python3", "node-tool": "#!/usr/bin/env node"}.items():
                (Path(folder) / name).write_text(first + "\n")
            self.assertEqual(listed("python", folder), ["old-tool", "part.py", "tool"])
            self.assertEqual(listed("shell", folder), ["lib.sh", "run", "start.build"])

    def test_every_program_of_this_repo_is_checked(self):
        """No file of bin/ and scripts/ is missed: all but the two lists and llm.cmd (for Windows) are Python or shell."""
        found = listed("python", REPO) + listed("shell", REPO)
        for folder in ("bin", "scripts"):
            for path in (REPO / folder).iterdir():
                if path.is_file() and path.suffix not in (".txt", ".cmd"):
                    self.assertEqual(found.count(f"{folder}/{path.name}"), 1, path.name)


class Linter(unittest.TestCase):
    def lint(self, text):
        with tempfile.TemporaryDirectory() as folder:
            program = Path(folder) / "program"
            program.write_text(text)
            done = subprocess.run([REPO / "scripts" / "lint-python.sh", program], capture_output=True, text=True)
        if done.returncode == 3:
            self.skipTest("no internet for the linter")
        return done.returncode, done.stdout

    def test_it_finds_real_mistakes_and_noqa_does_not_hide_them(self):
        for text, problem in (("print(nmae)\n", "undefined name 'nmae'"), ("import os  # noqa\n", "'os' imported but unused")):
            code, out = self.lint(text)
            self.assertEqual(code, 1)
            self.assertIn(problem, out)

    def test_good_code_passes(self):
        self.assertEqual(self.lint("import os\nprint(os.name)\n"), (0, ""))


if __name__ == "__main__":
    unittest.main()
