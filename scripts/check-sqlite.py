#!/usr/bin/env python3
"""No new code uses SQLite: the box has PostgreSQL (HL-20). The files that may use it are in sqlite-files.txt next to this
script: the backup of other programs' .db files, and old change scripts. A listed file that is gone, or that no longer
uses SQLite, must leave the list.

  check-sqlite.py    check every file git knows; exit 1 with what is wrong"""
import re
import subprocess
import sys
from pathlib import Path

SOURCE = {".py", ".java", ".kt", ".ts", ".tsx", ".js", ".mjs", ".cjs", ".sh", ".rs", ".go"}
PACKAGES_RE = re.compile(r"(^|/)(pom\.xml|package\.json|pyproject\.toml|requirements[^/]*\.txt|build\.gradle(\.kts)?|Cargo\.toml)$")
# The libraries and the sqlite3 command; the word alone may be in a comment or in test data.
USE_RE = re.compile(r"sqlite3|sqlite-jdbc|org\.sqlite|jdbc:sqlite|sqlite://|(node|bun):sqlite|better-sqlite|aiosqlite|\bapsw\b"
                    r"|\bsql\.js\b|rusqlite", re.IGNORECASE)
LIST = Path(__file__).resolve().with_name("sqlite-files.txt")


def uses_sqlite(path, name):
    if path.is_symlink() or not path.is_file():
        return False
    if PACKAGES_RE.search(name):
        return "sqlite" in path.read_text(errors="replace").lower()
    if path.suffix not in SOURCE and (path.suffix or path.read_bytes()[:2] != b"#!"):
        return False
    return bool(USE_RE.search(path.read_text(errors="replace")))


def problems(root, allowed):
    names = subprocess.run(["git", "-C", root, "ls-files", "-z", "--cached", "--others", "--exclude-standard"],
                           check=True, capture_output=True, text=True).stdout.split("\0")
    found = {name for name in names if name and uses_sqlite(root / name, name)}
    return ([f"{name}: uses SQLite. Use the box's PostgreSQL (scripts/lib/postgres.sh)." for name in sorted(found - allowed)]
            + [f"{name}: gone, or no longer uses SQLite. Remove it from {LIST.name}." for name in sorted(allowed - found)])


def main():
    root = Path(subprocess.run(["git", "-C", LIST.parent, "rev-parse", "--show-toplevel"], check=True,
                               capture_output=True, text=True).stdout.strip())
    allowed = {line.strip() for line in LIST.read_text().splitlines() if line.strip() and not line.startswith("#")}
    wrong = problems(root, allowed)
    print("\n".join(wrong) or f"only the {len(allowed)} listed files use SQLite")
    return 1 if wrong else 0


if __name__ == "__main__":
    sys.exit(main())
