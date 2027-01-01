"""The log of every change to the box: one JSON line each, readable for everyone."""
import json

from homelab_shared.clock import now


class ChangeLog:
    def __init__(self, path):
        self._path = path

    def record(self, **entry):
        self._path.parent.mkdir(parents=True, exist_ok=True)
        with self._path.open("a") as file:
            file.write(json.dumps({"at": now(), **entry}, ensure_ascii=False) + "\n")
        self._path.chmod(0o644)

    def entries(self):
        """Oldest first."""
        try:
            return [json.loads(line) for line in self._path.read_text().splitlines() if line.strip()]
        except OSError:
            return []
