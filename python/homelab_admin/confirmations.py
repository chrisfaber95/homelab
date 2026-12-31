"""Changes to the firewall, network or SSH that wait for Chris: confirmed in time, or put back."""
from homelab_shared.clock import has_passed

STATE = "pending"


class Confirmations:
    def __init__(self, store, change_log, notifier, health, buttons, snapshots, lock):
        self._store, self._log, self._notifier, self._health = store, change_log, notifier, health
        self._buttons, self._snapshots, self._lock = buttons, snapshots, lock

    def waiting(self):
        return self._store.load(STATE, {})

    def ask(self, change, summary):
        """For the safety net, which holds the lock. Returns the deadline."""
        request = {**self._buttons.new(), "summary": summary}
        self._store.save(STATE, {**self.waiting(), change: request})  # first on disk: a crash can't lose the way back
        self._notifier.send(
            f"Confirm {change} within {self._buttons.minutes} min",
            f"{summary}\nThe firewall or the network changed. Does SSH to homelab still work? Then confirm. "
            f"Without a confirmation everything goes back by itself.\nVia SSH: sudo homelab-admin confirm {change}",
            actions=self._buttons.actions(change, request["key"]), priority=5)
        return request["deadline"]

    def confirm(self, change, by):
        with self._lock:
            waiting = self.waiting()
            if change not in waiting:
                return False
            summary = waiting.pop(change)["summary"]
            self._log.record(kind="confirmed", change=change, summary=summary, user=by, ok=True)
            self._store.save(STATE, waiting)
        self._notifier.send(f"{change} confirmed", summary, priority=2)
        return True

    def expire(self):
        with self._lock:
            for change, request in self.waiting().items():
                if has_passed(request["deadline"]):
                    self._put_back(change, request["summary"])

    def _put_back(self, change, summary):
        errors = self._snapshots.of(change).restore(revert=True)
        self._log.record(kind="rollback", change=change, summary=summary, ok=not errors,
                         result="niet bevestigd binnen de tijd; teruggedraaid"
                         + (f" ({'; '.join(errors)})" if errors else ""), **self._health.after_change())
        self._store.save(STATE, {name: request for name, request in self.waiting().items() if name != change})
        self._notifier.send(f"{change} rolled back",
                            f"{summary}\nNot confirmed in time: the previous configuration is back.", priority=5)
