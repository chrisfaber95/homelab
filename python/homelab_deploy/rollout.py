"""One deploy: build the commit, switch to it, and go back to the previous release when it doesn't start."""
from homelab_shared.clock import now

from .commands import NotInstalled, StepError
from .log import log

KITT = "kitt"  # its deploys also start the voice check (H-034)


class Rollout:
    def __init__(self, releases, deployers, health, clones, voice_check):
        self._releases, self._deployers, self._health = releases, deployers, health
        self._clones, self._voice_check = clones, voice_check

    def deploy(self, name, kind, sha, state):
        """Returns `state` with the result in it."""
        deployer, previous = self._deployers[kind], state.get("deployed_sha")
        log(name, f"deploy {sha[:7]} (nu {previous[:7] if previous else 'niets'})")
        result = state["last_deploy"] = {"at": now(), "sha": sha, "ok": False, "message": ""}
        try:
            release = self._built_release(deployer, name, sha)
        except StepError as e:
            # Nothing was switched: the previous version keeps running.
            self._fail(name, result, f"build mislukt: {e}", retry=True)
            return state
        self._releases.point_current(name, sha)
        try:
            deployer.start(name, release)
            self._health.check(name)
        except StepError as e:
            self._fail(name, result, f"start mislukt: {e}", retry=isinstance(e, NotInstalled))
            result["message"] += self._go_back(deployer, name, previous)
            return state
        result.update(ok=True, message="gedeployd")
        state.update(deployed_sha=sha, deployed_subject=self._clones.subject(name, sha), previous_sha=previous)
        self._releases.prune(name, keep={sha, previous})
        deployer.tidy(name)
        log(name, f"{sha[:7]} draait")
        if name == KITT:
            self._voice_check.request()
        return state

    def _built_release(self, deployer, name, sha):
        release, built = self._releases.make(name, sha, deployer.build_mark(name))
        if not built:
            deployer.build(name, release)
            self._releases.mark_built(release, deployer.build_mark(name))
        return release

    @staticmethod
    def _fail(name, result, message, retry):
        result.update(message=message, retry=retry)
        log(name, message)

    def _go_back(self, deployer, name, previous):
        """What to add to the message."""
        if not previous or not self._releases.path(name, previous).is_dir():
            return ""
        self._releases.point_current(name, previous)
        try:
            deployer.go_back(name, self._releases.path(name, previous))
            return f"; terug naar {previous[:7]}"
        except StepError as e:
            return f"; terugzetten naar {previous[:7]} mislukte ook: {e}"
