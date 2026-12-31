"""homelab-admin (HL-1): nothing from main runs as root before its CI is green. main is a real git repo on disk;
GitHub's answer about CI is a fake. Run: python3 -m unittest discover -s tests"""
import subprocess
import unittest
from datetime import datetime, timezone
from unittest import mock

from admin_box import AdminBox
from homelab_shared.github import GitHubApi, GitHubError


class Main:
    """The main branch on GitHub: commits, and what CI said about the newest one."""

    def __init__(self, test, folder):
        self.folder, self.runs, self.workflow, self.down = folder, [], True, False
        folder.mkdir()
        self.git("init", "--quiet", "--initial-branch=main")
        self.commit("changes/README", "nothing yet")
        patch = mock.patch.object(GitHubApi, "get", lambda api, path: self.answer(path))
        patch.start()
        test.addCleanup(patch.stop)

    def git(self, *args):
        return subprocess.run(["git", "-C", self.folder, "-c", "user.name=t", "-c", "user.email=t@example.invalid", *args],
                              check=True, capture_output=True, text=True).stdout.strip()

    def commit(self, path, text):
        file = self.folder / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(text)
        self.git("add", "-A")
        self.git("commit", "--quiet", "-m", path)
        self.runs = []

    def ci(self, conclusion):
        self.runs = [{"name": "ci", "status": "completed" if conclusion else "in_progress", "conclusion": conclusion,
                      "head_branch": "main", "head_sha": self.sha(), "html_url": "https://x/run/1"}]

    def sha(self):
        return self.git("rev-parse", "HEAD")

    def answer(self, path):
        if self.down:
            raise GitHubError("GitHub API: HTTP 502")
        if path.endswith("/branches/main"):
            now = datetime.now(timezone.utc).isoformat()
            return {"commit": {"sha": self.sha(), "commit": {"committer": {"date": now}}}}
        if "/contents/.github/workflows" in path:
            return [{"name": "ci.yml"}] if self.workflow else None
        if "/actions/runs" in path:
            return {"workflow_runs": self.runs}
        raise AssertionError(f"asked for more than main itself: {path}")


class BoxAndMain(unittest.TestCase):
    def setUp(self):
        self.box = AdminBox(self, NO_FETCH="0")
        self.main = Main(self, self.box.root / "origin")
        subprocess.run(["rm", "-rf", self.box.repo], check=True)
        subprocess.run(["git", "clone", "--quiet", self.main.folder, self.box.repo], check=True)
        self.box.start()
        self.main.commit("changes/0001-first/apply.sh", f"#!/bin/bash\n# first\necho first >> {self.box.root}/runs\n")

    def runs(self):
        path = self.box.root / "runs"
        return path.read_text().split() if path.exists() else []


class WaitsForCi(BoxAndMain):
    def test_red_commit_runs_nothing(self):
        self.main.ci("failure")
        self.box.round()
        self.assertEqual(self.runs(), [])
        self.assertFalse((self.box.repo / "changes" / "0001-first").exists())

    def test_commit_with_ci_still_running_waits(self):
        self.box.round()  # no run started yet
        self.main.ci(None)
        self.box.round()
        self.assertEqual(self.runs(), [])
        self.assertEqual(self.box.messages, [])
        self.assertIn("waits for CI", self.box.ask(cmd="status")["text"])
        self.main.ci("success")
        self.box.round()
        self.assertEqual(self.runs(), ["first"])

    def test_green_commit_runs_once(self):
        self.main.ci("success")
        self.box.round()
        self.box.round()
        self.box.start()
        self.box.round()
        self.assertEqual(self.runs(), ["first"])

    def test_green_commit_reruns_a_changed_install_script_once(self):
        script = f"#!/bin/bash\n# homelab-rerun: root\necho install >> {self.box.root}/runs\n"
        self.main.commit("scripts/10-app.sh", script)
        self.main.ci("success")
        self.box.round()
        self.main.commit("scripts/10-app.sh", script + "true\n")
        self.main.ci("failure")
        self.box.round()
        self.assertEqual(self.runs(), ["first"])
        self.main.commit("scripts/10-app.sh", script + "true  # repaired\n")
        self.main.ci("success")
        self.box.round()
        self.box.round()
        self.assertEqual(self.runs(), ["first", "install"])

    def test_red_commit_sends_one_message_also_after_a_restart(self):
        self.main.ci("failure")
        self.box.round()
        self.box.round()
        self.box.start()
        self.box.round()
        self.assertEqual(len(self.box.messages), 1)
        self.assertIn(self.main.sha()[:7], self.box.messages[0])
        self.assertIn("MAIN IS NOT USED", self.box.ask(cmd="status")["text"])

    def test_commit_without_a_workflow_is_not_trusted(self):
        """Otherwise a commit that removes the workflow would run unjudged."""
        self.main.workflow = False
        self.box.round()
        self.assertEqual(self.runs(), [])

    def test_only_skipped_runs_judge_nothing(self):
        self.main.ci("skipped")
        self.box.round()
        self.assertEqual(self.runs(), [])

    def test_github_down_keeps_the_previous_version(self):
        self.main.ci("success")
        self.main.down = True
        self.box.round()
        self.assertEqual(self.runs(), [])
        self.main.down = False
        self.box.round()
        self.assertEqual(self.runs(), ["first"])


class SkipCi(BoxAndMain):
    """The emergency command: one commit, only for a sudo user."""

    def skip(self, commit=None, user="chris", admin=True, reason="box is broken"):
        return self.box.ask(user=user, admin=admin, cmd="skip-ci", commit=commit or self.main.sha()[:10], reason=reason)

    def test_claude_is_refused(self):
        self.main.ci("failure")
        for user in ("claude", "inbox", "inbox-runner"):
            reply = self.skip(user=user, admin=False)
            self.assertFalse(reply["ok"])
            self.assertIn("geweigerd", reply["text"])
        self.box.round()
        self.assertEqual(self.runs(), [])
        self.assertEqual(self.box.log("refused")[0]["action"], "skip-ci")

    def test_lets_this_commit_through(self):
        self.main.ci("failure")
        self.assertTrue(self.skip()["ok"])
        self.box.round()
        self.assertEqual(self.runs(), ["first"])
        self.assertEqual(self.box.log("skip-ci")[0]["user"], "chris")

    def test_does_not_let_a_later_commit_through(self):
        self.skip()
        self.main.commit("changes/0002-second/apply.sh", f"#!/bin/bash\n# second\necho second >> {self.box.root}/runs\n")
        self.main.ci("failure")
        self.box.round()
        self.assertEqual(self.runs(), [])

    def test_needs_a_commit_and_a_reason(self):
        for asked in ({"commit": "main"}, {"commit": "abc"}, {"reason": ""}):
            self.assertFalse(self.skip(**asked)["ok"])


if __name__ == "__main__":
    unittest.main()
