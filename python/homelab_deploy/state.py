"""What is known of each repo: one JSON file per repo. homelab-health and the homelab page read them too. A name that
starts with _ is not a repo."""
from homelab_shared.json_file import read_json, write_json


class StateStore:
    def __init__(self, folder):
        self._folder = folder

    def read(self, name):
        return read_json(self._folder / f"{name}.json", {})

    def write(self, name, state):
        write_json(self._folder / f"{name}.json", state)

    def repos(self):
        return sorted(file.stem for file in self._folder.glob("*.json") if not file.stem.startswith("_"))

    def remove(self, name):
        (self._folder / f"{name}.json").unlink(missing_ok=True)
