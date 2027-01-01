"""The sync loop: a round every POLL_SECONDS, or at once after a hint."""
from homelab_shared.clock import now

STATE = "_loop"


class DeployLoop:
    def __init__(self, round_, hints, store, poll_seconds, start_apps):
        """`start_apps`: what to do once, after a (re)boot."""
        self._round, self._hints, self._store = round_, hints, store
        self._poll_seconds, self._start_apps = poll_seconds, start_apps

    def run(self, once=False):
        self._hints.open()
        if once:
            self._run_round(None, {})
            return
        self._round.run()
        self._start_apps()
        only, hints = None, {}
        while True:
            if self._run_round(only, hints):
                only, hints = set(), {}  # the other repos were just checked: deploy the next one without asking GitHub
                continue
            self._hints.wait(self._poll_seconds)
            hints = self._hints.take()
            only = set(hints) if hints else None

    def _run_round(self, only, hints):
        busy = self._round.run(only, hints)
        self._store.write(STATE, {"at": now(), "poll_seconds": self._poll_seconds})
        return busy
