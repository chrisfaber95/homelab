"""Writes database dumps into the backup folder."""
import os
import subprocess

from .databases import DumpError


class DumpFolder:
    def __init__(self, folder):
        self._folder = folder

    def write(self, database, stamp):
        """Dump to a temporary file (0600) and rename it, so a half-written dump never has the final name. Returns the
        file name, or None when the database does not exist. Raises DumpError when the dump fails."""
        if not database.exists():
            return None
        name = f"homelab-{stamp}.{database.name}.dump"
        partial = self._folder / f".{name}.tmp"
        error = self._run(database.dump_command(), partial)
        if error is not None or partial.stat().st_size == 0:
            partial.unlink(missing_ok=True)
            raise DumpError(f"pg_dump {database.name}: {error or 'empty output'}")
        partial.rename(self._folder / name)
        return name

    def write_all(self, databases, stamp):
        """Every database gets its turn, also after a failure: (file names, missing databases, errors)."""
        written, missing, errors = [], [], []
        for database in databases:
            try:
                name = self.write(database, stamp)
            except DumpError as e:
                errors.append(str(e))
                continue
            if name:
                written.append(name)
            else:
                missing.append(f"database {database.name}")
        return written, missing, errors

    def of(self, database):
        """The dumps of this database, newest first."""
        return sorted(self._folder.glob(f"homelab-*.{database.name}.dump"), reverse=True)

    @staticmethod
    def _run(command, target):
        """The command's error text, or None when it worked."""
        with open(os.open(target, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "wb") as out:
            done = subprocess.run(command, cwd="/", stdout=out, stderr=subprocess.PIPE)
        return None if done.returncode == 0 else done.stderr.decode(errors="replace").strip() or f"exit {done.returncode}"
