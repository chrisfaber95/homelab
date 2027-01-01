"""What homelab-admin remembers: one JSON file per subject in the state folder."""
from homelab_shared.json_file import read_json, write_json


class StateStore:
    def __init__(self, folder):
        self._folder = folder

    def load(self, name, default):
        return read_json(self._folder / f"{name}.json", default)

    def save(self, name, value):
        write_json(self._folder / f"{name}.json", value)
