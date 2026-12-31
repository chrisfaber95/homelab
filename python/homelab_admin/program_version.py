"""Has an install script (20-monitor.sh, 21-inbox.sh) replaced this program while it runs?"""
import hashlib

from .hashing import file_hash


class ProgramVersion:
    """The start file and all shared Python code, as they were when the program started."""

    def __init__(self, program, python_folder):
        self._program, self._python_folder = program, python_folder
        self._started_with = self._hash()

    def is_replaced(self):
        return self._program.is_file() and self._hash() != self._started_with

    def _hash(self):
        files = [self._program] + sorted(self._python_folder.resolve().rglob("*.py"))
        return hashlib.sha256(b"".join(file_hash(file).encode() for file in files)).hexdigest()


class FixedVersion:
    """Test mode: never replaced."""

    def is_replaced(self):
        return False
