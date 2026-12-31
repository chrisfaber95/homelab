"""Small JSON files in which the programs keep their state."""
import json


def read_json(path, default):
    """`default` when the file isn't there or can't be read."""
    try:
        return json.loads(path.read_text())
    except (OSError, ValueError):
        return default


def write_json(path, value, mode=None):
    """In one step: a crash halfway leaves the previous version. `mode`: who may read it, whatever the umask is."""
    path.parent.mkdir(parents=True, exist_ok=True)
    new = path.with_name(f".{path.name}.tmp")
    new.write_text(json.dumps(value, indent=2))
    if mode is not None:
        new.chmod(mode)
    new.replace(path)
