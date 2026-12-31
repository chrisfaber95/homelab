"""homelab-deploy CI gate (H-030): green, red, cancelled, timed out, no CI, a later green commit after a skipped one,
notify once, hints. GitHub is a fake `api_json`; deploys and the clone sync are recorded, nothing is built.
Run: python3 -m unittest discover -s tests"""
import importlib.machinery
import importlib.util
import os
import tempfile
import unittest
from unittest import mock
from datetime import datetime, timedelta, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TMP = tempfile.mkdtemp(prefix="deploy-gate-")
os.environ.update(DEPLOY_ROOT=TMP, NTFY_FAKE="1")
loader = importlib.machinery.SourceFileLoader("homelab_deploy", str(ROOT / "bin" / "homelab-deploy"))
spec = importlib.util.spec_from_loader("homelab_deploy", loader)
hd = importlib.util.module_from_spec(spec)
loader.exec_module(hd)

NOW = datetime(2026, 11, 29, 12, 0, tzinfo=timezone.utc)


def iso(minutes_ago):
    return (NOW - timedelta(minutes=minutes_ago)).isoformat().replace("+00:00", "Z")


def run(conclusion=None, status=None, sha="a" * 40, name="ci", url="https://github.com/o/r/actions/runs/1"):
    return {"name": name, "head_sha": sha, "head_branch": "main", "html_url": url,
            "status": status or ("completed" if conclusion else "in_progress"), "conclusion": conclusion}


PR_HEAD = "c" * 40


def pr(number=7, merged="a" * 40, head=PR_HEAD):
    return {"number": number, "merge_commit_sha": merged, "head": {"sha": head}}


def pr_run(conclusion=None, status=None, sha=PR_HEAD, name="ci"):
    return {**run(conclusion, status, sha=sha, name=name), "head_branch": "feature", "event": "pull_request"}


class FakeGitHub:
    def __init__(self, sha="a" * 40, age=5, workflows=True, runs=(), pulls=(), pr_runs=(), ci_on_main=False):
        self.ci_on_main = ci_on_main
        self.sha, self.age, self.workflows, self.runs = sha, age, workflows, list(runs)
        self.pulls, self.pr_runs = list(pulls), list(pr_runs)

    def __call__(self, path):
        if path.endswith("/branches/main"):
            return {"commit": {"sha": self.sha, "commit": {"committer": {"date": iso(self.age)}}}}
        if "/contents/.github/workflows" in path:
            assert f"ref={self.sha}" in path  # looks at the commit it found, not at a name
            return [{"name": "ci.yml"}] if self.workflows else None
        if f"/commits/{self.sha}/pulls" in path:
            return self.pulls
        if "/actions/runs" in path and "event=pull_request" in path:
            assert f"head_sha={PR_HEAD}" in path  # the PR's head commit, not the merge commit
            return {"workflow_runs": self.pr_runs}
        if "branch=main&event=push" in path:
            return {"workflow_runs": [run("success", sha="f" * 40)] if self.ci_on_main else []}
        if "/actions/runs" in path:
            assert f"head_sha={self.sha}" in path
            return {"workflow_runs": self.runs}
        raise AssertionError(path)


class Gate(unittest.TestCase):
    def gate(self, **kw):
        with mock.patch.object(hd, "api_json", FakeGitHub(**kw)):
            return hd.ci_gate("o/r", at=NOW)

    def test_green(self):
        g = self.gate(runs=[run("success"), run("skipped")])
        self.assertEqual((g["status"], g["sha"]), ("ok", "a" * 40))

    def test_red_names_the_run(self):
        g = self.gate(runs=[run("success"), run("failure", name="tests", url="https://x/run/9")])
        self.assertEqual((g["status"], g["url"]), ("failed", "https://x/run/9"))
        self.assertIn("tests", g["detail"])

    def test_red_wins_over_a_run_still_busy(self):
        self.assertEqual(self.gate(runs=[run(), run("failure")])["status"], "failed")

    def test_cancelled_is_its_own_verdict_and_names_the_run(self):
        g = self.gate(runs=[run("success"), {**run("cancelled", url="https://x/run/9"), "id": 9}])
        self.assertEqual((g["status"], g["run"], g["url"]), ("cancelled", 9, "https://x/run/9"))

    def test_red_or_busy_wins_over_cancelled(self):
        self.assertEqual(self.gate(runs=[run("cancelled"), run("failure")])["status"], "failed")
        self.assertEqual(self.gate(runs=[run("cancelled"), run()])["status"], "waiting")

    def test_waiting_then_timed_out(self):
        self.assertEqual(self.gate(age=10, runs=[run()])["status"], "waiting")
        self.assertEqual(self.gate(age=10, runs=[])["status"], "waiting")  # CI not started yet
        self.assertEqual(self.gate(age=31, runs=[run()])["status"], "timeout")
        self.assertEqual(self.gate(age=31, runs=[])["status"], "timeout")

    def test_no_workflow_means_no_ci(self):
        self.assertEqual(self.gate(workflows=False)["status"], "none")

    def test_ignores_runs_of_other_commits_and_branches(self):
        other = run("failure", sha="b" * 40)
        pr = {**run("failure"), "head_branch": "feature"}
        self.assertEqual(self.gate(runs=[other, pr, run("success")])["status"], "ok")

    def test_ci_only_on_pull_requests_uses_the_prs_runs(self):
        # forge, kitt, pixel-quest: `on: pull_request` only, so main's merge commit never gets a run of its own
        g = self.gate(age=600, pulls=[pr()], pr_runs=[pr_run("success")])
        self.assertEqual(g["status"], "ok")
        self.assertIn("PR #7", g["detail"])
        self.assertEqual(self.gate(age=600, pulls=[pr()], pr_runs=[pr_run("failure")])["status"], "failed")
        self.assertEqual(self.gate(age=5, pulls=[pr()], pr_runs=[pr_run()])["status"], "waiting")

    def test_pr_runs_only_of_the_pr_that_made_this_commit(self):
        other = pr(merged="d" * 40)  # GitHub also lists a PR that merely contains the commit
        self.assertEqual(self.gate(age=31, pulls=[other])["status"], "timeout")
        stray = pr_run("failure", sha="e" * 40)
        self.assertEqual(self.gate(pulls=[pr()], pr_runs=[stray, pr_run("success")])["status"], "ok")

    def test_runs_on_main_win_over_the_pr(self):
        g = self.gate(runs=[run("success")], pulls=[pr()], pr_runs=[pr_run("failure")])
        self.assertEqual(g["status"], "ok")

    def test_repo_with_ci_on_main_waits_for_that_run_before_looking_at_the_pr(self):
        pr_green = {"pulls": [pr()], "pr_runs": [pr_run("success")]}
        self.assertEqual(self.gate(age=1, ci_on_main=True, **pr_green)["status"], "waiting")
        self.assertEqual(self.gate(age=1, ci_on_main=False, **pr_green)["status"], "ok")
        self.assertEqual(self.gate(age=6, ci_on_main=True, **pr_green)["status"], "ok")  # that run never came

    def test_not_a_github_repo(self):
        with self.assertRaises(hd.StepError):
            hd.ci_gate("/some/local/path")


class Base(unittest.TestCase):
    """cycle() with a fake gate: which commit is synced and deployed, and who is told."""

    def patch(self, name, value):
        p = mock.patch.object(hd, name, value)
        p.start()
        self.addCleanup(p.stop)

    def setUp(self):
        self.root = Path(tempfile.mkdtemp(dir=TMP))
        self.patch("DEPLOY_ROOT", self.root)
        self.patch("REPOS", self.root / "repos")
        self.patch("RELEASES", self.root / "releases")
        self.patch("STATE", self.root / "state")
        patch = mock.patch.dict(hd.CONF, HOMELAB_REPO="o/homelab")
        patch.start()
        self.addCleanup(patch.stop)
        (hd.REPOS / "homelab" / "config").mkdir(parents=True)
        (hd.REPOS / "homelab" / "config" / "repos.conf").write_text("homelab o/homelab sync\napp o/app service\n")
        (hd.RELEASES / "app" / "current").mkdir(parents=True)  # a release exists: "deployed" means running
        self.gates, self.deployed, self.messages, self.synced = {}, [], [], []
        self.patch("ci_gate", lambda repo: self.gates[repo])
        self.patch("sync_clone", lambda name, repo, sha: (self.synced.append((name, sha)), sha)[1])
        self.patch("notify", lambda title, msg: (self.messages.append((title, msg)), True)[1])
        self.patch("subject", lambda name, sha: f"commit {sha[:7]}")
        self.patch("compose_running", lambda name: (True, ""))

        def fake_deploy(name, kind, sha, state):
            self.deployed.append((name, sha))
            state.update(deployed_sha=sha, last_deploy={"at": hd.now(), "sha": sha, "ok": True, "message": "ok"})
            return state
        self.patch("deploy", fake_deploy)
        self.gates["o/homelab"] = {"sha": "h" * 40, "status": "none", "url": None, "detail": "no CI"}

    def set_app(self, sha, status, url=None, detail="", run=None):
        self.gates["o/app"] = {"sha": sha * 40, "status": status, "url": url, "detail": detail, "run": run}


class Cycle(Base):
    def test_green_commit_is_deployed(self):
        self.set_app("1", "ok")
        hd.cycle()
        self.assertEqual(self.deployed, [("app", "1" * 40)])

    def test_red_commit_is_skipped_and_notified_once_across_restarts(self):
        self.set_app("1", "ok")
        hd.cycle()
        self.deployed.clear()
        self.set_app("2", "failed", "https://x/run/9", "tests: failure")
        hd.cycle()
        hd.cycle()
        self.assertEqual(self.deployed, [])
        self.assertEqual(hd.read_state("app")["deployed_sha"], "1" * 40)  # the previous version keeps running
        self.assertEqual(len(self.messages), 1)
        self.assertIn("app", self.messages[0][0] + self.messages[0][1])
        self.assertIn("https://x/run/9", self.messages[0][1])
        hd.cycle()  # a restart reads the same state file
        self.assertEqual(len(self.messages), 1)
        self.set_app("3", "failed", "https://x/run/10", "tests: failure")  # another red commit does notify
        hd.cycle()
        self.assertEqual(len(self.messages), 2)

    def test_failed_notification_is_retried(self):
        self.set_app("2", "failed", "https://x/run/9")
        self.patch("notify", lambda title, msg: False)
        hd.cycle()
        self.patch("notify", lambda title, msg: (self.messages.append((title, msg)), True)[1])
        hd.cycle()
        self.assertEqual(len(self.messages), 1)

    def test_waiting_and_timeout_deploy_nothing(self):
        for status in ("waiting", "timeout"):
            self.set_app("4", status)
            hd.cycle()
        self.assertEqual(self.deployed, [])
        self.assertNotIn(("app", "4" * 40), self.synced)
        self.assertEqual(self.messages, [])

    def test_later_green_commit_after_a_skipped_one(self):
        self.set_app("1", "failed", "https://x/run/9")
        hd.cycle()
        self.set_app("2", "ok")
        hd.cycle()
        self.assertEqual(self.deployed, [("app", "2" * 40)])

    def test_no_ci_deploys_and_says_so(self):
        self.set_app("5", "none", detail="no CI")
        hd.cycle()
        self.assertEqual(self.deployed, [("app", "5" * 40)])
        self.assertIn("no CI", hd.ci_line(hd.read_state("app")))

    def test_status_lines(self):
        self.set_app("1", "ok")
        hd.cycle()
        self.assertIn("deployed", hd.ci_line(hd.read_state("app")))
        self.set_app("2", "waiting", detail="1 run(s) busy")
        hd.cycle()
        self.assertIn("waiting for CI", hd.ci_line(hd.read_state("app")))
        self.set_app("3", "failed", "https://x/run/9", "tests: failure")
        hd.cycle()
        line = hd.ci_line(hd.read_state("app"))
        self.assertIn("skipped", line)
        self.assertIn("https://x/run/9", line)

    def test_at_most_one_deploy_per_round(self):
        (hd.REPOS / "homelab" / "config" / "repos.conf").write_text(
            "homelab o/homelab sync\napp o/app service\nweb o/web service\n")
        (hd.RELEASES / "web" / "current").mkdir(parents=True)
        self.set_app("1", "ok")
        self.gates["o/web"] = {"sha": "2" * 40, "status": "ok", "url": None, "detail": ""}
        self.assertTrue(hd.cycle())
        self.assertEqual(len(self.deployed), 1)

    def test_build_retry_after_30_minutes_still_applies(self):
        self.set_app("1", "ok")
        hd.write_state("app", {"deployed_sha": "0" * 40, "last_deploy": {
            "at": (datetime.now(timezone.utc) - timedelta(minutes=31)).isoformat(), "sha": "1" * 40,
            "ok": False, "retry": True, "message": "build mislukt"}})
        hd.cycle()
        self.assertEqual(self.deployed, [("app", "1" * 40)])


class Cancelled(Base):
    """A cancelled run is not a failure (HL-6)."""

    def setUp(self):
        super().setUp()
        self.asked, self.answer = [], None
        self.patch("rerun_ci", lambda repo, run: (self.asked.append((repo, run)), self.answer)[1])
        self.set_app("1", "ok")
        hd.cycle()
        self.deployed.clear()
        self.set_app("2", "cancelled", "https://x/run/9", "ci was cancelled", run=9)

    def test_is_started_again_once_without_a_message(self):
        hd.cycle()
        self.assertEqual(self.asked, [("o/app", 9)])
        self.assertEqual((self.deployed, self.messages), ([], []))
        self.set_app("2", "ok")
        hd.cycle()
        self.assertEqual(self.deployed, [("app", "2" * 40)])

    def test_cancelled_again_sends_one_message(self):
        for _ in range(3):
            hd.cycle()
        self.assertEqual(len(self.asked), 1)
        self.assertEqual(len(self.messages), 1)
        self.assertIn("CI not judged: app", self.messages[0][0])

    def test_refusal_is_in_the_message(self):
        self.answer = "HTTP 403"
        hd.cycle()
        hd.cycle()
        self.assertEqual(len(self.messages), 1)
        self.assertIn("GitHub refused to start it again (HTTP 403)", self.messages[0][1])
        self.assertIn("https://x/run/9", self.messages[0][1])

    def test_shows_as_not_judged_and_does_not_turn_the_deploy_check_red(self):
        hd.cycle()
        hd.write_state("_loop", {"at": hd.now(), "poll_seconds": 600})
        line = hd.ci_line(hd.read_state("app"))
        self.assertIn("not judged: ci was cancelled https://x/run/9", line)
        self.assertIn("1111111 keeps running", line)
        with mock.patch("builtins.print"):
            self.assertEqual(hd.cmd_status(), 0)


class Hints(Base):
    def test_hint_for_unknown_repo_changes_nothing(self):
        self.assertEqual(hd.cmd_hint("nope"), 1)
        self.assertFalse(hd.hint_dir().exists() and any(hd.hint_dir().iterdir()))

    def test_hint_checks_only_that_repo_and_is_recorded(self):
        self.set_app("1", "ok")
        hd.cycle()
        self.assertEqual(hd.read_state("app")["last_check"]["trigger"], "poll")
        self.assertEqual(hd.cmd_hint("app"), 0)
        calls = []
        self.patch("ci_gate", lambda repo: (calls.append(repo), self.gates[repo])[1])
        self.set_app("2", "waiting")
        hints = hd.take_hints()
        self.assertEqual(list(hints), ["app"])
        self.assertEqual(hd.take_hints(), {})  # consumed
        hd.cycle(only=set(hints), hints=hints)
        self.assertEqual(calls, ["o/app"])
        state = hd.read_state("app")
        self.assertEqual((state["last_check"]["trigger"], state["last_check"]["sha"]), ("hint", "2" * 40))
        self.assertTrue(state["last_hint_at"])


if __name__ == "__main__":
    unittest.main()
