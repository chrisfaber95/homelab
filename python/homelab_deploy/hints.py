"""Hints: a file with the name of a repo asks the loop to check that repo now. It carries nothing else; the loop asks
GitHub for the rest."""
import time
from datetime import datetime, timezone


class Hints:
    def __init__(self, folder):
        self.folder = folder

    def open(self):
        """Any local account may leave a name; only deploy can read or remove one."""
        self.folder.mkdir(parents=True, exist_ok=True)
        self.folder.chmod(0o1733)

    def add(self, name):
        self.folder.mkdir(parents=True, exist_ok=True)
        (self.folder / name).touch()

    def take(self):
        """Uses them up: {repo name: when the hint arrived}."""
        hints = {}
        try:
            files = list(self.folder.iterdir())
        except OSError:
            return hints
        for f in files:
            try:
                hints[f.name] = datetime.fromtimestamp(f.stat().st_mtime, timezone.utc).isoformat(timespec="seconds")
                f.unlink()
            except OSError:
                pass
        return hints

    def wait(self, seconds):
        """Until there is one, at most this long."""
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            if self.folder.is_dir() and any(self.folder.iterdir()):
                return
            time.sleep(1)
