"""homelab-deploy asks for the voice check (H-034) after a successful kitt deploy, and not after a failed one or another repo.
Nothing is built or started: the release, build and start steps are fakes. Run: python3 -m unittest tests.test_deploy_voice_check"""
import unittest
from pathlib import Path
from unittest import mock

from deploy_box import DeployBox as hd

from homelab_deploy.rollout import Rollout


class KittDeployRequestsVoiceCheck(unittest.TestCase):
    def deploy(self, name, start_error=None):
        releases, deployer = mock.Mock(), mock.Mock()
        releases.make.return_value = (Path("r"), True)
        deployer.start.side_effect = start_error
        clones, voice_check = mock.Mock(**{"subject.return_value": "s"}), mock.Mock()
        Rollout(releases, {"service": deployer}, mock.Mock(), clones, voice_check).deploy(name, "service", "a" * 40, {})
        request = voice_check.request
        return request

    def test_kitt_deploy_requests_it(self):
        self.deploy("kitt").assert_called_once()

    def test_other_repo_does_not(self):
        self.deploy("f1-dashboard").assert_not_called()

    def test_failed_kitt_deploy_does_not(self):
        self.deploy("kitt", start_error=hd.StepError("boom")).assert_not_called()


if __name__ == "__main__":
    unittest.main()
