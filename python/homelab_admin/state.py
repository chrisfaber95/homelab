"""What homelab-admin remembers: one JSON file per subject in the state folder."""
import json


class StateStore:
    def __init__(self, folder):
        self._folder = folder

    def load(self, name, default):
        try:
            return json.loads((self._folder / f"{name}.json").read_text())
        except (OSError, ValueError):
            return default

    def save(self, name, value):
        """In one step: a crash halfway leaves the previous version."""
        self._folder.mkdir(parents=True, exist_ok=True)
        new = self._folder / f".{name}.tmp"
        new.write_text(json.dumps(value, indent=2))
        new.replace(self._folder / f"{name}.json")
