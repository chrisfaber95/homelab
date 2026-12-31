"""homelab-deploy in a folder of its own, for its tests. The parts are the real ones; what a test wants to decide itself
(GitHub's verdict, the clones, a whole deploy, messages) is a function of the box that the test replaces."""
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "python"))

from homelab_deploy import cli, status_report  # noqa: E402
from homelab_deploy.app_health import AppHealth  # noqa: E402
from homelab_deploy.commands import StepError  # noqa: E402
from homelab_deploy.commit_gate import CommitGate, GitHubMain  # noqa: E402
from homelab_deploy.hints import Hints  # noqa: E402
from homelab_deploy.kinds.deployer import Deployer  # noqa: E402
from homelab_deploy.kinds.sync import SyncDeployer  # noqa: E402
from homelab_deploy.releases import ReleaseStore  # noqa: E402
from homelab_deploy.removal import Removal  # noqa: E402
from homelab_deploy.repo_check import RepoCheck  # noqa: E402
from homelab_deploy.repo_list import RepoList  # noqa: E402
from homelab_deploy.round import Round  # noqa: E402
from homelab_deploy.state import StateStore  # noqa: E402
from homelab_deploy.voice_check import VoiceCheck  # noqa: E402
from homelab_shared.clock import now  # noqa: E402


class GitHub:
    """Only `get`, as GitHubApi has it."""

    def __init__(self, get):
        self.get = get


def verdict(get, repo, at=None):
    return GitHubMain(GitHub(get)).verdict(repo, at)


class DeployBox:
    now, ci_line, StepError = staticmethod(now), staticmethod(status_report.ci_line), StepError

    def __init__(self, root):
        self.REPOS, self.RELEASES = root / "repos", root / "releases"
        config = self.REPOS / "homelab" / "config"
        store, self._hints = StateStore(root / "state"), Hints(root / "state" / "_hints")
        self.read_state, self.write_state = store.read, store.write
        self._list = RepoList(config / "repos.conf", "o/homelab")
        self._report = status_report.StatusReport(store)
        releases = ReleaseStore(self.RELEASES, self.REPOS)
        deployers = {"sync": SyncDeployer(self, VoiceCheck(root / "state")), "service": Deployer()}
        check = RepoCheck(store, CommitGate(self, self), self, releases, deployers, AppHealth(config / "none", 0))
        self.cycle = Round(self._list, check, self, Removal(store, self, releases, deployers, root / "cache"), store,
                           deployers).run
        self.take_hints = self._hints.take

    # What the parts call, handed on to what the test chose. The box stands in for GitHub, the clones and the phone.
    def verdict(self, repo):
        return self.ci_gate(repo)

    def rerun(self, repo, run):
        return self.rerun_ci(repo, run)

    def sync(self, name, repo, sha):
        return self.sync_clone(name, repo, sha)

    def send(self, title, message, **options):
        return self.notify(title, message)

    def ci_gate(self, repo):
        raise NotImplementedError

    rerun_ci = sync_clone = notify = subject = deploy = ci_gate

    def cmd_status(self):
        return cli.status(self._report)

    def cmd_hint(self, name):
        return cli.hint(self._list, self._hints, name)

    def hint_dir(self):
        return self._hints.folder
