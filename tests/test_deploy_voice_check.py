"""homelab-deploy asks for the voice check (H-034) after a successful kitt deploy, and not after a failed one or another repo.
Nothing is built or started: the release, build and start steps are fakes. Run: python3 -m unittest tests.test_deploy_voice_check"""
import importlib.machinery
import importlib.util
import os
import tempfile
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parent.parent
TMP = tempfile.mkdtemp(prefix="deploy-voice-")
os.environ.update(DEPLOY_ROOT=TMP, NTFY_FAKE="1")
loader = importlib.machinery.SourceFileLoader("homelab_deploy_voice", str(ROOT / "bin" / "homelab-deploy"))
spec = importlib.util.spec_from_loader("homelab_deploy_voice", loader)
hd = importlib.util.module_from_spec(spec)
loader.exec_module(hd)


class KittDeployRequestsVoiceCheck(unittest.TestCase):
    def deploy(self, name, start_error=None):
        sha = "a" * 40
        with mock.patch.object(hd, "make_release", return_value=(Path(TMP) / "r", True)), \
                mock.patch.object(hd, "point_current"), mock.patch.object(hd, "prune"), \
                mock.patch.object(hd, "subject", return_value="s"), \
                mock.patch.object(hd, "start", side_effect=start_error), \
                mock.patch.object(hd, "request_voice_check") as request:
            hd.deploy(name, "service", sha, {})
        return request

    def test_kitt_deploy_requests_it(self):
        self.deploy("kitt").assert_called_once()

    def test_other_repo_does_not(self):
        self.deploy("f1-dashboard").assert_not_called()

    def test_failed_kitt_deploy_does_not(self):
        self.deploy("kitt", start_error=hd.StepError("boom")).assert_not_called()


if __name__ == "__main__":
    unittest.main()
