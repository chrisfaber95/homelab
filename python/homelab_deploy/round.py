"""One round: check the repos, then at most one deploy, so that a sync never waits long for a build."""
from homelab_shared.clock import seconds_since

from .config import HOMELAB
from .log import log

RETRY_SECONDS = 30 * 60  # a build that failed (npm out of reach, for example) is tried again after this


class Round:
    def __init__(self, repo_list, check, rollout, removal, store, deployers):
        self._list, self._check, self._rollout, self._removal = repo_list, check, rollout, removal
        self._store, self._deployers = store, deployers

    def run(self, only=None, hints=None):
        """Checks the repos in `only`, or all. `hints`: {name: time} of the repos that a hint asked for. True when it
        deployed something: then the next round should follow at once."""
        def look(name, repo, kind):
            return self._check.look(name, repo, kind, only is None or name in only, (hints or {}).get(name))

        homelab = look(HOMELAB, self._list.homelab_repo, "sync")  # first: it holds the list
        if not self._list.exists():
            self._store.write(HOMELAB, homelab)
            return False
        try:
            entries = self._list.load()
        except OSError as e:
            log(HOMELAB, f"repos.conf niet te lezen: {e}")
            return False
        states = {}
        for name, repo, kind in entries:
            state = homelab | {"repo": repo, "kind": kind} if name == HOMELAB else look(name, repo, kind)
            self._check.observe(name, kind, state)
            self._store.write(name, state)
            states[name] = state
        self._removal.remove_all_but(states)
        return self._deploy_one(entries, states)

    def _deploy_one(self, entries, states):
        for name, _, kind in entries:
            state = states[name]
            if self._deployers[kind].has_releases and self._is_due(state):
                self._store.write(name, self._rollout.deploy(name, kind, state["synced_sha"], state))
                return True
        return False

    @staticmethod
    def _is_due(state):
        target, last = state.get("synced_sha"), state.get("last_deploy") or {}
        if not target or target == state.get("deployed_sha"):
            return False
        if last.get("sha") == target and not last.get("ok"):
            # This commit failed before: it waits for a new push, or for another try.
            return bool(last.get("retry")) and seconds_since(last["at"]) >= RETRY_SECONDS
        return True
