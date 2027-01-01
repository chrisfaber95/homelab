"""The settings of homelab-deploy: config/deploy.conf next to bin/, read once at the start and handed to each part."""
from dataclasses import dataclass
from pathlib import Path

from homelab_shared.github import DEFAULT_API
from homelab_shared.settings import read_settings

HOMELAB = "homelab"


@dataclass(frozen=True)
class DeployConfig:
    root: Path
    homelab_repo: str
    token_file: Path
    github_api: str
    ntfy_port: int
    ntfy_topic: str
    ntfy_token_file: Path
    pretend_messages: bool  # NTFY_FAKE=1
    env_dir: Path
    systemctl: str
    settle_seconds: int
    health_wait_seconds: int
    poll_seconds: int

    @classmethod
    def load(cls, folder, env):
        """A setting can be replaced by an environment variable of the same name. The defaults are for a deploy.conf
        that is older than the program: 20-monitor.sh installs the program without it."""
        conf = read_settings(folder / "deploy.conf", env=env)
        return cls(
            root=Path(conf["DEPLOY_ROOT"]),
            homelab_repo=conf["HOMELAB_REPO"],
            token_file=Path(conf["TOKEN_FILE"]),
            github_api=conf.get("GITHUB_API", DEFAULT_API),
            ntfy_port=int(conf.get("NTFY_PORT", "8102")),
            ntfy_topic=conf.get("NTFY_TOPIC", "homelab"),
            ntfy_token_file=Path(conf.get("NTFY_TOKEN_FILE", "/etc/homelab/deploy-ntfy-token")),
            pretend_messages=env.get("NTFY_FAKE") == "1",
            env_dir=Path(conf.get("ENV_DIR") or "/etc/homelab"),
            systemctl=env.get("SYSTEMCTL", "systemctl"),
            settle_seconds=int(conf["SERVICE_SETTLE_SECONDS"]),
            health_wait_seconds=int(conf.get("HEALTH_WAIT_SECONDS", "60")),
            poll_seconds=int(conf["POLL_SECONDS"]))

    @property
    def repos(self):
        return self.root / "repos"

    @property
    def releases(self):
        return self.root / "releases"

    @property
    def state(self):
        return self.root / "state"

    @property
    def cache(self):
        return self.root / "cache"

    @property
    def homelab_clone(self):
        """Holds the repo list, the health addresses and the build scripts."""
        return self.repos / HOMELAB
