"""The settings of homelab-admin: config/*.conf next to bin/, read once at the start and then handed to each part."""
from dataclasses import dataclass
from pathlib import Path

from homelab_shared.github import DEFAULT_API

FILES = ("deploy.conf", "admin.conf", "backup.conf")
# What the box keeps before an approved change, to be able to go back.
SNAP_PATHS = ("/etc/ufw /etc/netplan /etc/ssh /etc/systemd/resolved.conf /etc/systemd/resolved.conf.d "
              "/etc/systemd/network")


@dataclass(frozen=True)
class AdminConfig:
    state_dir: Path
    repo_dir: Path
    log_file: Path
    socket: Path
    token_file: Path
    homelab_repo: str
    github_api: str
    ntfy_port: int
    ntfy_topic: str
    ntfy_token_file: Path
    tailnet_name: str
    confirm_port: int
    confirm_seconds: int
    ssh_key_user: str
    poll_seconds: int
    summary_hour: int
    monitor_dir: Path
    snap_paths: tuple
    git_home: str
    fetch: bool  # False: use the clone as it is (NO_FETCH=1)
    test_mode: "TestMode | None"

    @classmethod
    def load(cls, folder, env):
        """A setting in one of the files can be replaced by an environment variable of the same name."""
        conf = {key: env.get(key, value) for key, value in read_files(folder).items()}
        return cls(
            state_dir=Path(conf["STATE_DIR"]),
            repo_dir=Path(conf["REPO_DIR"]),
            log_file=Path(conf["LOG_FILE"]),
            socket=Path(conf["SOCKET"]),
            token_file=Path(conf["TOKEN_FILE"]),
            homelab_repo=conf["HOMELAB_REPO"],
            github_api=conf.get("GITHUB_API", DEFAULT_API),
            ntfy_port=int(conf["NTFY_PORT"]),
            ntfy_topic=conf["NTFY_TOPIC"],
            # Not a setting: deploy.conf has another NTFY_TOKEN_FILE, of the deploy account.
            ntfy_token_file=Path("/etc/homelab/ntfy-token"),
            tailnet_name=conf["TAILNET_NAME"],
            confirm_port=int(conf["CONFIRM_PORT"]),
            confirm_seconds=int(conf["CONFIRM_SECONDS"]),
            ssh_key_user=conf["SSH_KEY_USER"],
            poll_seconds=int(conf["POLL_SECONDS"]),
            summary_hour=int(conf["SUMMARY_HOUR"]),
            monitor_dir=Path(conf.get("MONITOR_DIR", "/var/lib/homelab/monitor")),
            snap_paths=tuple(Path(path) for path in env.get("SNAP_PATHS", SNAP_PATHS).split()),
            git_home=env.get("GIT_HOME", "/root"),
            fetch=env.get("NO_FETCH") != "1",
            test_mode=TestMode.load(env))


@dataclass(frozen=True)
class TestMode:
    """HOMELAB_ADMIN_FAKE=1: root's commands are only logged, and the box's own answers come from these settings."""
    ufw_status: str
    reachable: bool
    keys_dir: Path

    @classmethod
    def load(cls, env):
        if env.get("HOMELAB_ADMIN_FAKE") != "1":
            return None
        return cls(ufw_status=env.get("FAKE_UFW_STATUS", ""), reachable=env.get("FAKE_REACHABLE", "1") == "1",
                   keys_dir=Path(env["AUTH_KEYS_DIR"]))


def read_files(folder):
    """KEY="value" lines; a later file wins."""
    conf = {}
    for path in (folder / name for name in FILES):
        for line in path.read_text().splitlines() if path.exists() else []:
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                key, value = line.split("=", 1)
                conf[key.strip()] = value.strip().strip('"')
    return conf
