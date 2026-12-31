"""config/machine.conf in the repo: the packages and tailnet ports the box must have, also after a rebuild."""
from homelab_shared.clock import now

from .firewall import parse_port
from .hashing import file_hash

STATE = "machine"


class MachineList:
    def __init__(self, path):
        self._path = path

    def digest(self):
        return file_hash(self._path) if self._path.is_file() else None

    def entries(self):
        """("package", name) and ("port", "8150/tcp"), in the order of the file."""
        lines = self._path.read_text().splitlines() if self._path.is_file() else []
        parts = [tuple(line.split("#", 1)[0].split()) for line in lines]
        return [entry for entry in parts if len(entry) == 2 and entry[0] in ("package", "port")]

    def unrecorded(self, change_log):
        """What was done directly and a rebuild would not bring back, one line each."""
        listed, out = set(self.entries()), []
        for (kind, name), state in direct_changes(change_log).items():
            if state in ("geïnstalleerd", "open") and (kind, name) not in listed:
                out.append(f"{kind} {name} ({state}, zet het in config/machine.conf)")
            if state == "dicht" and (kind, name) in listed:
                out.append(f"{kind} {name} (dicht, maar staat nog in config/machine.conf)")
        return out


def direct_changes(change_log):
    """The last state of everything the direct path changed: {(kind, name): state}."""
    current = {}
    for entry in change_log.entries():
        if entry["kind"] != "instant" or not entry.get("ok") or not entry.get("changed"):
            continue
        args = entry.get("args", [])
        if entry["action"] == "package" and args[:1] == ["install"]:
            current.update({("package", name): "geïnstalleerd" for name in args[1:]})
        elif entry["action"] == "port" and len(args) == 2:
            port, protocol = parse_port(args[1])
            current[("port", f"{port}/{protocol}")] = "open" if args[0] == "open" else "dicht"
    return current


class MachineReconciler:
    """Installs and opens what is on the list and missing, after a merge that changes the list."""

    def __init__(self, machine_list, package_action, port_action, firewall, store, change_log, lock):
        self._list, self._packages, self._ports, self._firewall = machine_list, package_action, port_action, firewall
        self._store, self._log, self._lock = store, change_log, lock

    def reconcile(self):
        digest = self._list.digest()
        if not digest or self._store.load(STATE, {}).get("sha256") == digest:
            return
        results, ok = [], True
        with self._lock:
            try:
                self._add_missing(results)
            except Exception as e:
                ok = False
                results.append(f"mislukt: {e}")
            if results:
                self._log.record(kind="machine", ok=ok, result="; ".join(results))
        if ok:
            self._store.save(STATE, {"sha256": digest, "at": now()})

    def _add_missing(self, results):
        """Adds a line to `results` per step, so what was done before an error is reported too."""
        packages = [name for kind, name in self._list.entries() if kind == "package"]
        if packages:
            results.append(self._packages.perform(["install", *packages])[0])
        for kind, name in self._list.entries():
            if kind == "port" and not self._firewall.is_open(*parse_port(name)):
                results.append(self._ports.perform(["open", name])[0])
