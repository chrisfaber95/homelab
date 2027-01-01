"""Which commit of main may be deployed (H-030): only one that passed its CI. Tells Chris when one did not."""
from homelab_shared.ci_gate import CiGate
from homelab_shared.clock import now
from homelab_shared.github import GitHubError

from .commands import StepError
from .log import log


class GitHubMain:
    """What GitHub says about main of a repo."""

    def __init__(self, github):
        self._github = github

    def verdict(self, repo, at=None):
        """homelab_shared.ci_gate; a StepError when GitHub can't be asked."""
        try:
            return CiGate(self._github.get).check(repo, at)
        except GitHubError as e:
            raise StepError(str(e))

    def rerun(self, repo, run):
        """Starts a cancelled run again; the reason when GitHub refuses."""
        try:
            self._github.post(f"repos/{repo}/actions/runs/{run}/rerun")
            return None
        except GitHubError as e:
            return str(e)


class CommitGate:
    def __init__(self, main, notifier):
        self._main, self._notifier = main, notifier

    def approved_commit(self, name, repo, state, trigger):
        """The newest commit of main when it may be deployed, else None. What was found goes into `state`."""
        gate = self._main.verdict(repo)
        return gate["sha"] if self.apply(name, state, gate, trigger) else None

    def apply(self, name, state, gate, trigger):
        """Records the verdict in `state`; True when the commit may be deployed."""
        short = gate["sha"][:7]
        state["ci"] = {"sha": gate["sha"], "status": gate["status"], "url": gate["url"], "detail": gate["detail"],
                       "at": now()}
        previous = state.get("last_check")
        if previous and previous.get("sha") != gate["sha"]:
            # The first check that saw this commit: homelab-health compares its trigger with last_hint_at.
            state["last_found"] = {"at": now(), "sha": gate["sha"], "trigger": trigger}
        state["last_check"] = {"at": now(), "sha": gate["sha"], "trigger": trigger}
        if gate["status"] == "failed":
            self._tell_once(state, gate, f"CI failed: {name}", f"{name} {short} not deployed ({gate['detail']}). ")
        if gate["status"] == "cancelled":
            self._handle_cancelled(name, state, gate)
        if gate["status"] not in ("ok", "none"):
            log(name, f"{short} not deployed: {gate['status']} ({gate['detail']})")
        return gate["status"] in ("ok", "none")

    def _handle_cancelled(self, name, state, gate):
        """A cancelled run says nothing about the code: start it again once per commit. Refused, or cancelled again: one
        message, because then the commit waits for a person."""
        rerun, short = state.get("rerun") or {}, gate["sha"][:7]
        if rerun.get("sha") != gate["sha"]:
            refused = self._main.rerun(state["repo"], gate["run"])
            rerun = state["rerun"] = {"sha": gate["sha"], "at": now(), "refused": refused}
            if refused is None:
                log(name, f"{short}: cancelled CI run {gate['run']} started again")
                return
        why = f"GitHub refused to start it again ({rerun['refused']})" if rerun["refused"] else "it was started again once"
        self._tell_once(state, gate, f"CI not judged: {name}",
                        f"{name} {short} not deployed: {gate['detail']}, and {why}. Run it again on GitHub: ")

    def _tell_once(self, state, gate, title, message):
        """One message per commit. It is remembered in the state file, so a restart doesn't send it again; a message that
        could not be sent is tried again."""
        if state.get("notified_sha") != gate["sha"] and \
                self._notifier.send(title, f"{message}{gate['url'] or ''}".strip(), priority=4):
            state["notified_sha"] = gate["sha"]
