"""A repo that left config/repos.conf: stop the app and clear away its clone, releases and cache."""
import shutil

from .commands import StepError
from .log import log


class Removal:
    def __init__(self, store, clones, releases, deployers, cache):
        self._store, self._clones, self._releases = store, clones, releases
        self._deployers, self._cache = deployers, cache

    def remove_all_but(self, listed):
        for name in self._store.repos():
            if name not in listed:
                self._remove(name)

    def _remove(self, name):
        log(name, "niet meer in de lijst: stoppen en opruimen")
        deployer = self._deployers.get(self._store.read(name).get("kind"))
        try:
            if deployer:
                deployer.stop(name, self._releases.current(name))
        except StepError as e:
            log(name, f"stoppen mislukt: {e}")
            return  # the next round tries again
        self._clones.remove(name)
        self._releases.remove(name)
        shutil.rmtree(self._cache / name, ignore_errors=True)
        self._store.remove(name)
