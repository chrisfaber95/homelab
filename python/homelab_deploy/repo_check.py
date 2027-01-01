"""The check of one repo: what is on main, may it be deployed, and does the app still run."""
from homelab_shared.clock import now

from .commands import StepError
from .log import log


class RepoCheck:
    def __init__(self, store, gate, clones, releases, deployers, health):
        self._store, self._gate, self._clones = store, gate, clones
        self._releases, self._deployers, self._health = releases, deployers, health

    def look(self, name, repo, kind, wanted, hinted_at):
        """The state of the repo; when it is `wanted`, after asking GitHub."""
        state = self._store.read(name) | {"name": name, "repo": repo, "kind": kind}
        if self._deployers[kind].has_releases and state.get("deployed_sha") and \
                not self._releases.current(name).exists():
            # It was a `sync` repo before (or its releases are gone): "deployed" only meant synced, nothing was ever
            # built. Forget it, or the commit would count as running and the app would never start.
            log(name, "no release on disk: forgetting the synced-only deploy, so this commit gets built")
            for key in ("deployed_sha", "deployed_subject", "previous_sha", "last_deploy"):
                state.pop(key, None)
        if hinted_at:
            state["last_hint_at"] = hinted_at
        if wanted:
            self._ask_github(name, repo, state, "hint" if hinted_at else "poll")
        return state

    def observe(self, name, kind, state):
        url = self._health.url(name)
        state["health"] = {"url": url.url, "status": url.status} if url else None  # homelab-health reads it here
        self._deployers[kind].observe(name, state)

    def _ask_github(self, name, repo, state, trigger):
        """The deploy-clone (and synced_sha) only moves to a commit that passed its CI."""
        try:
            sha = self._gate.approved_commit(name, repo, state, trigger)
            if sha:
                state["synced_sha"] = self._clones.sync(name, repo, sha)
            state["synced_at"], state["sync_error"] = now(), None
        except StepError as e:
            state["sync_error"] = str(e)
            log(name, f"sync mislukt: {e}")
