"""Puts the parts of homelab-deploy together."""
from homelab_shared.github import GitHubApi
from homelab_shared.ntfy import Notifier, PretendNotifier

from .app_health import AppHealth
from .commands import Git
from .commit_gate import CommitGate, GitHubMain
from .hints import Hints
from .kinds.compose import ComposeDeployer
from .kinds.service import ServiceDeployer
from .kinds.sync import SyncDeployer
from .log import log
from .loop import DeployLoop
from .releases import ReleaseStore
from .removal import Removal
from .repo_check import RepoCheck
from .repo_list import RepoList
from .repo_sync import RepoSync
from .rollout import Rollout
from .round import Round
from .state import StateStore
from .status_report import StatusReport
from .voice_check import VoiceCheck


class DeployService:
    def __init__(self, config):
        homelab = config.homelab_clone
        self.repo_list = RepoList(homelab / "config" / "repos.conf", config.homelab_repo)
        self.store, self.hints = StateStore(config.state), Hints(config.state / "_hints")
        self.releases = ReleaseStore(config.releases, config.repos)
        self.report = StatusReport(self.store)

        clones, voice_check = RepoSync(config.repos, Git(config.token_file)), VoiceCheck(config.state)
        health = AppHealth(homelab / "config" / "health-urls.conf", config.health_wait_seconds)
        self._deployers = {
            "sync": SyncDeployer(clones, voice_check),
            "compose": ComposeDeployer(self.releases, config.env_dir),
            "service": ServiceDeployer(config.systemctl, config.settle_seconds, homelab / "deploy", config.cache)}
        self.rollout = Rollout(self.releases, self._deployers, health, clones, voice_check)

        github = GitHubApi(config.token_file, config.github_api, "homelab-deploy")
        gate = CommitGate(GitHubMain(github), notifier(config))
        check = RepoCheck(self.store, gate, clones, self.releases, self._deployers, health)
        removal = Removal(self.store, clones, self.releases, self._deployers, config.cache)
        self.loop = DeployLoop(Round(self.repo_list, check, self.rollout, removal, self.store, self._deployers),
                               self.hints, self.store, config.poll_seconds, self.start_apps)

    def start_apps(self):
        """After a (re)boot: compose projects start again from the release they had."""
        for name, _, kind in self.repo_list.load() if self.repo_list.exists() else []:
            current = self.releases.current(name)
            if current.exists():
                self._deployers[kind].start_after_boot(name, current.resolve())


def notifier(config):
    if config.pretend_messages:
        return PretendNotifier(lambda line: print(line, flush=True))
    return Notifier(config.ntfy_port, config.ntfy_topic, config.ntfy_token_file, "warning",
                    lambda problem: log("ntfy", problem))
