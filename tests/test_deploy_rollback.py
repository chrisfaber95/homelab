"""homelab-deploy (HL-3): a release that does not start gives way to the previous one. systemctl is a small script,
the releases are real folders. Run: python3 -m unittest discover -s tests"""
import os
import shutil
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from admin_box import load_program

OLD, NEW = "a" * 40, "b" * 40
# Logs what is asked; a unit counts as running only when the release in use has a file `works`.
SYSTEMCTL = """#!/usr/bin/env bash
echo "$1 $2" >> "{root}/calls"
if [[ $1 == show ]]; then
  state=failed; [[ -e "{root}/releases/app/current/works" ]] && state=active
  printf 'LoadState=loaded\\nActiveState=%s\\nNRestarts=0\\n' "$state"
fi
"""


class Rollback(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp(prefix="deploy-rollback-"))
        self.addCleanup(shutil.rmtree, self.root, ignore_errors=True)
        systemctl = self.root / "systemctl"
        systemctl.write_text(SYSTEMCTL.format(root=self.root))
        systemctl.chmod(0o755)
        env = {"DEPLOY_ROOT": str(self.root), "SYSTEMCTL": str(systemctl), "SERVICE_SETTLE_SECONDS": "0", "NTFY_FAKE": "1"}
        with mock.patch.dict(os.environ, env):
            self.deploy = load_program("homelab-deploy")
        self.deploy.log = lambda name, message: None
        (self.root / "repos" / "app").mkdir(parents=True)
        self.release(OLD, works=True)
        self.deploy.point_current("app", OLD)

    def release(self, sha, works):
        """A release that has been built already."""
        folder = self.root / "releases" / "app" / sha
        folder.mkdir(parents=True)
        (folder / ".homelab-built").write_text("")
        if works:
            (folder / "works").touch()

    def current(self):
        return (self.root / "releases" / "app" / "current").resolve().name

    def test_failed_start_returns_to_the_previous_release(self):
        self.release(NEW, works=False)
        state = self.deploy.deploy("app", "service", NEW, {"deployed_sha": OLD})
        self.assertEqual(self.current(), OLD)
        self.assertEqual(state["deployed_sha"], OLD)
        self.assertFalse(state["last_deploy"]["ok"])
        self.assertIn(f"terug naar {OLD[:7]}", state["last_deploy"]["message"])
        restarts = [call for call in (self.root / "calls").read_text().splitlines() if call.startswith("restart")]
        self.assertEqual(len(restarts), 2)  # the new release, and the previous one again

    def test_first_release_that_fails_has_nothing_to_return_to(self):
        self.release(NEW, works=False)
        state = self.deploy.deploy("app", "service", NEW, {})
        self.assertNotIn("deployed_sha", state)
        self.assertFalse(state["last_deploy"]["ok"])

    def test_good_start_keeps_the_previous_release_for_later(self):
        self.release(NEW, works=True)
        state = self.deploy.deploy("app", "service", NEW, {"deployed_sha": OLD})
        self.assertEqual(self.current(), NEW)
        self.assertEqual((state["deployed_sha"], state["previous_sha"]), (NEW, OLD))
        self.assertTrue((self.root / "releases" / "app" / OLD).is_dir())


if __name__ == "__main__":
    unittest.main()
