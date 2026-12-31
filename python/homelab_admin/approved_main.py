"""Which commit of homelab's main may run as root: only one that passed its CI, or one a sudo user let through."""
import re

from homelab_shared.github import GitHubError

STATE = "main_gate"
COMMIT_RE = re.compile(r"[0-9a-f]{7,40}")
RED = ("failed", "timeout", "cancelled")


class ApprovedMain:
    """Keeps root's clone on the newest approved commit. A commit that is not approved never reaches the clone, so its
    changes and scripts can't run.

    `git(*args)` runs git in the clone, `store` has load(name, default) and save(name, value), `log` records a line in
    the change log and `notify` sends a message to the phone."""

    def __init__(self, repo, gate, git, store, log, notify):
        self._repo, self._gate, self._git, self._store = repo, gate, git, store
        self._log, self._notify = log, notify

    def sync(self):
        self._git("fetch", "--quiet", "origin", "main")
        here, newest = self._commit("HEAD"), self._commit("origin/main")
        target = newest if newest == here or self._may_run(newest) else here
        self._git("reset", "--quiet", "--hard", target)
        self._git("clean", "-ffdxq")

    def let_through(self, commit, by, reason):
        """The emergency way past CI, for this one commit; the caller checks that `by` may do this."""
        if not COMMIT_RE.fullmatch(commit):
            raise ValueError("give the commit: at least 7 characters of its hash")
        self._store.save(STATE, {**self._store.load(STATE, {}), "let_through": commit})
        self._log(kind="skip-ci", change=commit, summary=reason, user=by, ok=True,
                  result="runs as soon as it is the newest commit on main, without waiting for CI")

    def status_line(self):
        """One line for `homelab-admin status`, or None when the newest commit is in use."""
        seen = self._store.load(STATE, {})
        if seen.get("status") in RED:
            return f"MAIN IS NOT USED: {seen['sha'][:7]}: {seen['detail']} {seen.get('url') or ''}".rstrip()
        if seen.get("status") in ("waiting", "unknown"):
            return f"Main {seen['sha'][:7]} waits for CI: {seen['detail']}"
        return None

    def _commit(self, name):
        """The hash of a commit; git's output can also hold a warning."""
        found = re.search(r"^[0-9a-f]{40}$", self._git("rev-parse", name), re.M)
        if not found:
            raise RuntimeError(f"git rev-parse {name} gave no commit")
        return found.group()

    def _may_run(self, commit):
        seen = self._store.load(STATE, {})
        if seen.get("let_through") and commit.startswith(seen["let_through"]):
            self._store.save(STATE, {"sha": commit, "status": "ok", "detail": "let through without CI", "url": None})
            return True
        verdict = self._ask(commit)
        seen.update(verdict)
        if verdict["status"] in RED and seen.get("notified") != commit:
            self._notify(f"homelab {commit[:7]} does not run: CI is not green",
                         f"{verdict['detail']}. The box stays on the previous version. {verdict['url'] or ''}\n"
                         f"Emergency: sudo homelab-admin skip-ci {commit[:7]} --reason \"...\"")
            seen["notified"] = commit  # on disk, so a restart doesn't send it again
        self._store.save(STATE, seen)
        return verdict["status"] == "ok"

    def _ask(self, commit):
        try:
            verdict = self._gate.check(self._repo)
        except GitHubError as e:
            return {"sha": commit, "status": "unknown", "detail": str(e), "url": None}
        if verdict["sha"] != commit:  # main moved between the fetch and the question: next round
            return {"sha": commit, "status": "waiting", "detail": "a newer commit just arrived", "url": None}
        return verdict
