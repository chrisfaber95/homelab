"""Approved changes: changes/<NNNN-name>/apply.sh in the repo, each run once as root after its merge."""
from homelab_shared.clock import now

from .hashing import file_hash
from .safety_net import Job

STATE = "applied"


class ChangeApplier:
    def __init__(self, folder, store, net, confirmations, lock):
        self._folder, self._store, self._net = folder, store, net
        self._confirmations, self._lock = confirmations, lock

    def apply_new(self):
        """In the order of their numbers. While one waits for its confirmation, the next one does not start."""
        for folder in sorted(self._folder.glob("[0-9]*")):
            if not (folder / "apply.sh").is_file() or self._is_done(folder):
                continue
            with self._lock:
                if self._confirmations.waiting():
                    return
                self._apply(folder)

    def _is_done(self, folder):
        """Applied before; a failed change only gets another try when its apply.sh changes."""
        before = self._store.load(STATE, {}).get(folder.name)
        return before and (before.get("ok") or before["sha256"] == file_hash(folder / "apply.sh"))

    def _apply(self, folder):
        script = folder / "apply.sh"
        digest = file_hash(script)
        ok = self._net.run(Job(folder.name, "approved", summary(folder), ["bash", str(script)]))
        self._store.save(STATE, {**self._store.load(STATE, {}), folder.name: {"sha256": digest, "at": now(), "ok": ok}})


def summary(folder):
    """The first comment line of apply.sh."""
    for line in (folder / "apply.sh").read_text().splitlines()[1:6]:
        if line.startswith("# "):
            return line[2:].strip()
    return folder.name
