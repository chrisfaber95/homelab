"""homelab-deploy (HL-16): what is particular to a compose repo, and a repo that leaves the list. docker is a small
script that logs what is asked. Run: python3 -m unittest discover -s tests"""
import os
import shutil
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from deploy_box import StepError

from homelab_deploy.kinds.compose import ComposeDeployer
from homelab_deploy.releases import ReleaseStore
from homelab_deploy.removal import Removal
from homelab_deploy.state import StateStore

DOCKER = """#!/usr/bin/env bash
echo "$*" >> "{root}/calls"
[[ -e "{root}/refuses" ]] && {{ echo "no space left" >&2; exit 1; }}
[[ $* == *" ps "* ]] && cat "{root}/ps"
exit 0
"""


class Compose(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp(prefix="deploy-kinds-"))
        self.addCleanup(shutil.rmtree, self.root, ignore_errors=True)
        docker = self.root / "bin" / "docker"
        docker.parent.mkdir()
        docker.write_text(DOCKER.format(root=self.root))
        docker.chmod(0o755)
        path = mock.patch.dict(os.environ, PATH=f"{docker.parent}:{os.environ['PATH']}")
        path.start()
        self.addCleanup(path.stop)
        self.releases = ReleaseStore(self.root / "releases", self.root / "repos")
        self.release = self.releases.path("web", "a" * 40)
        self.release.mkdir(parents=True)
        (self.release / "compose.yaml").write_text("services: {}\n")
        self.releases.point_current("web", "a" * 40)
        self.compose = ComposeDeployer(self.releases, self.root)

    def calls(self):
        return (self.root / "calls").read_text().splitlines()

    def running(self, *rows):
        (self.root / "ps").write_text("\n".join(rows))
        state = {}
        self.compose.observe("web", state)
        return state["running"], state["running_detail"]

    def test_running_means_every_container_and_none_unhealthy(self):
        up = '{"Service":"web","State":"running","Health":"healthy"}'
        self.assertEqual(self.running(up), (True, "1 container(s) draaien"))
        self.assertEqual(self.running(up, '{"Service":"db","State":"exited"}'), (False, "db: exited"))
        self.assertEqual(self.running('{"Service":"web","State":"running","Health":"unhealthy"}'),
                         (False, "web: running (unhealthy)"))
        self.assertEqual(self.running(), (False, "geen containers"))

    def test_the_file_with_secrets_is_given_only_when_it_is_there(self):
        self.compose.start("web", self.release)
        (self.root / "web.env").write_text("A=1\n")
        self.compose.start("web", self.release)
        self.assertNotIn("--env-file", self.calls()[0])
        self.assertIn(f"--env-file {self.root}/web.env up -d", self.calls()[1])

    def test_a_refusal_of_docker_is_a_step_error(self):
        (self.root / "refuses").touch()
        with self.assertRaisesRegex(StepError, "compose build: no space left"):
            self.compose.build("web", self.release)
        self.assertEqual(self.running()[0], False)

    def test_a_repo_that_left_the_list_is_stopped_and_cleared_away(self):
        store, clones = StateStore(self.root / "state"), mock.Mock()
        removal = Removal(store, clones, self.releases, {"compose": self.compose}, self.root / "cache")
        store.write("web", {"kind": "compose"})
        store.write("stays", {"kind": "compose"})
        (self.root / "refuses").touch()
        removal.remove_all_but({"stays"})
        self.assertEqual(store.repos(), ["stays", "web"])  # it could not be stopped: the next round tries again
        (self.root / "refuses").unlink()
        removal.remove_all_but({"stays"})
        self.assertEqual(store.repos(), ["stays"])
        self.assertIn("down --remove-orphans", self.calls()[-1])
        self.assertFalse((self.root / "releases" / "web").exists())
        clones.remove.assert_called_once_with("web")


if __name__ == "__main__":
    unittest.main()
