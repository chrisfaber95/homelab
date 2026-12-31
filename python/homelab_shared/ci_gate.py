"""The CI gate (H-030): has the newest commit on main of a repo passed its checks?"""
import re
from datetime import datetime, timezone

from .github import GitHubError

TIMEOUT = 30 * 60  # a commit whose CI hasn't finished by then is skipped (a later commit is still judged)
SLUG_RE = re.compile(r"^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")
MAIN_RUN_WAIT = 5 * 60  # how long a repo that runs CI on main gets to start that run
# A run that ended like this is red; "success", "neutral" and "skipped" are fine. "cancelled" says nothing about the code.
RED = {"failure", "timed_out", "startup_failure", "action_required", "stale"}


class CiGate:
    """Asks GitHub through `get(path)`: the parsed JSON, or None on a 404 (GitHubApi.get, or a fake in a test).

    `strict` is for code that runs as root: only a green run on main itself counts. Without it a repo without CI
    passes, and a repo whose CI runs only on pull requests is judged by the pull request the commit came from."""

    def __init__(self, get, strict=False):
        self._get = get
        self._strict = strict

    def check(self, repo, at=None):
        """Returns {"sha", "status", "url", "detail", "run"} (run: the id of that run, or None) for the current main commit; status is one of
          ok       every run completed fine
          none     no workflow on main (never with `strict`)
          waiting  runs not finished (or none started yet), under 30 minutes since the commit
          failed   a run failed (url is that run), or with `strict`: nothing judged this commit
          cancelled  a run was cancelled and none failed: not judged
          timeout  CI not finished 30 minutes after the commit
        Raises GitHubError when GitHub can't be asked; the caller then changes nothing."""
        if not SLUG_RE.match(repo):
            raise GitHubError(f"{repo!r} is not a GitHub owner/repo: no CI gate possible")
        branch = self._get(f"repos/{repo}/branches/main")
        if not branch or not branch.get("commit", {}).get("sha"):
            raise GitHubError("GitHub has no branch main")
        sha = branch["commit"]["sha"]
        if not self._has_workflows(repo, sha):
            if self._strict:
                return self._verdict(sha, "failed", "this commit has no CI workflow, so nothing judged it")
            return self._verdict(sha, "none", "no CI")
        age = self._age(branch, at or datetime.now(timezone.utc))
        runs, prefix = self._runs(repo, sha, age)
        return self._judge(sha, runs, prefix, age)

    def _judge(self, sha, runs, prefix, age):
        red = next((r for r in runs if r.get("status") == "completed" and r.get("conclusion") in RED), None)
        if red:
            return self._verdict(sha, "failed", f"{prefix}{red.get('name')}: {red.get('conclusion')}", red)
        busy = [r for r in runs if r.get("status") != "completed"]
        if busy or not runs:
            run = busy[0] if busy else None
            if age > TIMEOUT:
                return self._verdict(sha, "timeout", "CI not finished 30 minutes after the commit", run)
            return self._verdict(sha, "waiting", f"{prefix}{len(busy)} run(s) busy" if busy else "no run started yet", run)
        cancelled = next((r for r in runs if r.get("conclusion") == "cancelled"), None)
        if cancelled:
            return self._verdict(sha, "cancelled", f"{prefix}{cancelled.get('name')} was cancelled", cancelled)
        if self._strict and not any(r.get("conclusion") == "success" for r in runs):
            return self._verdict(sha, "failed", "every run was skipped, so nothing judged this commit",
                                 runs[0])
        return self._verdict(sha, "ok", f"{prefix}{len(runs)} run(s) passed")

    @staticmethod
    def _verdict(sha, status, detail, run=None):
        run = run or {}
        return {"sha": sha, "status": status, "url": run.get("html_url"), "detail": detail, "run": run.get("id")}

    @staticmethod
    def _age(branch, at):
        committed = branch["commit"]["commit"]["committer"]["date"].replace("Z", "+00:00")
        return (at - datetime.fromisoformat(committed)).total_seconds()

    def _has_workflows(self, repo, sha):
        files = self._get(f"repos/{repo}/contents/.github/workflows?ref={sha}")
        return any(isinstance(f, dict) and f.get("name", "").endswith((".yml", ".yaml")) for f in files or [])

    def _runs(self, repo, sha, age):
        """The runs that judge this commit, and what to put before the text about them."""
        data = self._get(f"repos/{repo}/actions/runs?head_sha={sha}&per_page=100") or {}
        runs = [r for r in data.get("workflow_runs", []) if r.get("head_sha") == sha and r.get("head_branch") == "main"]
        if runs or self._strict or (age < MAIN_RUN_WAIT and self._runs_on_main(repo)):
            return runs, ""
        # A repo whose CI runs only on pull requests (forge, kitt, pixel-quest) never has a run on main: judge the
        # merge commit by the CI of the pull request it came from, on that PR's head commit.
        runs, number = self._pull_request_runs(repo, sha)
        return runs, f"CI of PR #{number}: " if runs else ""

    def _runs_on_main(self, repo):
        """Has this repo ever run CI on main? Then the run for a commit that just landed is on its way."""
        data = self._get(f"repos/{repo}/actions/runs?branch=main&event=push&per_page=1") or {}
        return bool(data.get("workflow_runs"))

    def _pull_request_runs(self, repo, sha):
        """The runs of the pull request that `sha` merged (its head commit): (runs, PR number), or ([], None)."""
        pulls = self._get(f"repos/{repo}/commits/{sha}/pulls") or []
        pr = next((p for p in pulls if isinstance(p, dict) and p.get("merge_commit_sha") == sha
                   and p.get("head", {}).get("sha")), None)
        if not pr:
            return [], None
        head = pr["head"]["sha"]
        data = self._get(f"repos/{repo}/actions/runs?head_sha={head}&event=pull_request&per_page=100") or {}
        return [r for r in data.get("workflow_runs", [])
                if r.get("head_sha") == head and r.get("event") == "pull_request"], pr.get("number")
