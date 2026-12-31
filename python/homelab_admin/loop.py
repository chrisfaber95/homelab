"""The service's own work: every POLL_SECONDS a round, and in between the deadlines of open confirmations."""
import logging
import os
import time

from homelab_shared.clock import now

STATE = "loop"

log = logging.getLogger(__name__)


class Loop:
    def __init__(self, steps, check_deadlines, store, version, poll_seconds):
        """`steps`: what one round does, in this order. An error ends the round, not the loop."""
        self._steps, self._check_deadlines, self._store = steps, check_deadlines, store
        self._version, self._poll_seconds = version, poll_seconds

    def run(self):
        while True:
            self.round()
            self._restart_if_replaced()
            for _ in range(self._poll_seconds):
                time.sleep(1)
                self._check_deadlines()

    def round(self):
        try:
            for step in self._steps:
                step()
        except Exception as e:
            log.info("ronde mislukt: %s", e)
        self._store.save(STATE, {"at": now()})

    def _restart_if_replaced(self):
        """Exit, and systemd (Restart=always) starts the new version. Everything is on disk, open confirmations too."""
        if self._version.is_replaced():
            log.info("new version of homelab-admin installed; restarting")
            os._exit(0)
