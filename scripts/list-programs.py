#!/usr/bin/env python3
"""The Python or shell files of this repo, one per line: what CI checks (HL-13). Found by extension or by the first line
(#!), so a new program without an extension is checked without being added to a list.

  list-programs.py python|shell [folder]"""
import re
import subprocess
import sys
from pathlib import Path

LANGUAGES = {
    "python": (".py", re.compile(r"#!.*\bpython3?\b")),
    "shell": (".sh", re.compile(r"#!.*\b(ba|da)?sh\b")),
}
GENERATED = {"backend/mvnw"}  # from Maven


def programs(root, language):
    extension, first_line = LANGUAGES[language]
    names = subprocess.run(["git", "-C", root, "ls-files", "-z", "--cached", "--others", "--exclude-standard"],
                           check=True, capture_output=True, text=True).stdout.split("\0")
    for name in sorted(set(names) - GENERATED - {""}):
        path = root / name
        if path.is_symlink() or not path.is_file():
            continue
        with path.open("rb") as file:
            start = file.readline(200).decode(errors="replace")
        if path.suffix == extension or first_line.match(start):
            yield name


def main(args):
    if not args or args[0] not in LANGUAGES or len(args) > 2:
        print(__doc__, file=sys.stderr)
        return 2
    found = list(programs(Path(args[1] if len(args) == 2 else "."), args[0]))
    print("\n".join(found))
    return 0 if found else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
