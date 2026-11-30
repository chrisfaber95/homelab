"""homelab-health webhook checks (H-030): the receiver's unit, and a new main commit found by the poll that no
webhook announced. State files are written like homelab-deploy writes them; systemctl is a fake on PATH.
Run: python3 -m unittest discover -s tests"""
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SHA = "a" * 40


class HealthWebhook(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="health-webhook-"))
        (self.tmp / "state").mkdir()
        (self.tmp / "bin").mkdir()
        self.unit("active")

    def unit(self, active, load="loaded"):
        fake = self.tmp / "bin" / "systemctl"
        fake.write_text("#!/bin/sh\n"
                        f'if [ "$1" = show ]; then echo {load}; exit 0; fi\n'
                        f"echo {active}; [ {active} = active ]\n")
        fake.chmod(0o755)

    def state(self, name, **fields):
        (self.tmp / "state" / f"{name}.json").write_text(json.dumps({"name": name, **fields}))

    def health(self):
        env = os.environ | {"HEALTH_ONLY": "webhook", "STATE_DIR": str(self.tmp / "state"),
                            "PATH": f"{self.tmp / 'bin'}:{os.environ['PATH']}"}
        out = subprocess.run(["bash", str(ROOT / "bin" / "homelab-health")], env=env, capture_output=True, text=True)
        lines = {l.split()[1]: l for l in out.stdout.splitlines() if l.strip()}
        return out.returncode, lines

    def test_poll_found_commit_without_hint_is_reported(self):
        self.state("app", last_found={"at": "2026-11-29T12:00:00+00:00", "sha": SHA, "trigger": "poll"})
        code, lines = self.health()
        self.assertTrue(lines["webhook-miss"].startswith("WARN"))
        self.assertIn("app aaaaaaa", lines["webhook-miss"])
        self.assertEqual(code, 0)

    def test_poll_found_commit_with_older_hint_is_reported(self):
        self.state("app", last_hint_at="2026-11-29T11:00:00+00:00",
                   last_found={"at": "2026-11-29T12:00:00+00:00", "sha": SHA, "trigger": "poll"})
        self.assertTrue(self.health()[1]["webhook-miss"].startswith("WARN"))

    def test_hint_found_commit_is_fine(self):
        self.state("app", last_hint_at="2026-11-29T12:00:00+00:00",
                   last_found={"at": "2026-11-29T12:00:01+00:00", "sha": SHA, "trigger": "hint"})
        self.assertTrue(self.health()[1]["webhook-miss"].startswith("OK"))

    def test_hint_after_the_poll_is_fine(self):
        self.state("app", last_hint_at="2026-11-29T12:05:00+00:00",
                   last_found={"at": "2026-11-29T12:00:00+00:00", "sha": SHA, "trigger": "poll"})
        self.assertTrue(self.health()[1]["webhook-miss"].startswith("OK"))

    def test_no_found_commit_and_internal_files_are_fine(self):
        self.state("app", last_check={"at": "2026-11-29T12:00:00+00:00", "sha": SHA, "trigger": "poll"})
        self.state("_loop", last_found={"trigger": "poll", "at": "x", "sha": SHA})
        self.assertTrue(self.health()[1]["webhook-miss"].startswith("OK"))

    def test_receiver_running_is_ok(self):
        self.assertTrue(self.health()[1]["webhook"].startswith("OK"))

    def test_receiver_stopped_fails(self):
        self.unit("inactive")
        code, lines = self.health()
        self.assertTrue(lines["webhook"].startswith("FAIL"))
        self.assertEqual(code, 1)

    def test_receiver_not_installed_warns(self):
        self.unit("inactive", load="not-found")
        code, lines = self.health()
        self.assertTrue(lines["webhook"].startswith("WARN"))
        self.assertEqual(code, 0)


class DeployRecordsFound(unittest.TestCase):
    """homelab-deploy writes `last_found` only when a check sees a commit that differs from the last one."""

    def test_last_found_moves_only_on_a_new_commit(self):
        import importlib.machinery
        import importlib.util
        os.environ.setdefault("DEPLOY_ROOT", tempfile.mkdtemp(prefix="health-deploy-"))
        loader = importlib.machinery.SourceFileLoader("hd_found", str(ROOT / "bin" / "homelab-deploy"))
        hd = importlib.util.module_from_spec(importlib.util.spec_from_loader("hd_found", loader))
        loader.exec_module(hd)
        gate = {"sha": SHA, "status": "ok", "url": None, "detail": ""}
        state = {}
        hd.apply_gate("app", state, gate, "poll")
        self.assertNotIn("last_found", state)  # first ever check: nothing to compare with
        hd.apply_gate("app", state, gate | {"sha": "b" * 40}, "poll")
        self.assertEqual((state["last_found"]["sha"], state["last_found"]["trigger"]), ("b" * 40, "poll"))
        found = dict(state["last_found"])
        hd.apply_gate("app", state, gate | {"sha": "b" * 40}, "hint")
        self.assertEqual(state["last_found"], found)


if __name__ == "__main__":
    unittest.main()
