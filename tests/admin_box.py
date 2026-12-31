"""A pretend box for the tests of homelab-admin: its own folders, a fake network configuration and no root commands.

The tests drive the service as the real box does: a whole round of the loop, a message on the socket, a deadline that
passes. They know nothing of the parts behind it, so they keep their meaning when those change."""
import getpass
import importlib.machinery
import importlib.util
import json
import os
import shutil
import socket
import sys
import tempfile
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "python"))

from homelab_admin.config import AdminConfig  # noqa: E402
from homelab_admin.machine import PretendMachine  # noqa: E402
from homelab_admin.program_version import FixedVersion  # noqa: E402
from homelab_admin.requests import Peer  # noqa: E402
from homelab_admin.service import AdminService  # noqa: E402
from homelab_shared.github import GitHubApi  # noqa: E402


def load_program(name):
    """The program bin/<name> as a fresh module, so every test gets its own settings."""
    module_name = name.replace("-", "_")
    loader = importlib.machinery.SourceFileLoader(module_name, str(ROOT / "bin" / name))
    module = importlib.util.module_from_spec(importlib.util.spec_from_loader(module_name, loader))
    loader.exec_module(module)
    return module


class GitHubWithoutPullRequests(GitHubApi):
    def __init__(self, config):
        super().__init__(config.token_file, config.github_api)

    def get(self, path):
        return [] if "/pulls?" in path else GitHubApi.get(self, path)


class AdminBox:
    def __init__(self, test, **settings):
        self.root = Path(tempfile.mkdtemp(prefix="admin-box-"))
        test.addCleanup(shutil.rmtree, self.root, ignore_errors=True)
        self.network, self.repo, self.keys = self.root / "etc" / "netplan", self.root / "repo", self.root / "ssh"
        for folder in (self.network, self.repo / "changes", self.repo / "scripts", self.repo / "config", self.keys):
            folder.mkdir(parents=True)
        (self.network / "lan.yaml").write_text("before\n")
        env = {"HOMELAB_ADMIN_FAKE": "1", "NO_FETCH": "1", "STATE_DIR": self.root / "state", "REPO_DIR": self.repo,
               "LOG_FILE": self.root / "changes.jsonl", "SNAP_PATHS": self.network, "AUTH_KEYS_DIR": self.keys,
               "SSH_KEY_USER": getpass.getuser(), "SUMMARY_HOUR": "24", "CONFIRM_SECONDS": "300",
               "GIT_HOME": self.root, **settings}
        patch = mock.patch.dict(os.environ, {key: str(value) for key, value in env.items()})
        patch.start()
        test.addCleanup(patch.stop)
        self.messages = []
        self.start()

    def start(self):
        """Start the service; again = a restart, with the same files on disk."""
        config = AdminConfig.load(ROOT / "config", os.environ)
        machine = PretendMachine(config)
        machine.notifier = self
        self.service = AdminService(config, machine, FixedVersion(), GitHubWithoutPullRequests(config))
        self.admin = self.service.desk

    def send(self, title, message, **options):
        """The phone: every message of the service lands here."""
        self.messages.append(title)

    def lan(self):
        return (self.network / "lan.yaml").read_text().strip()

    def write_change(self, name, body, revert=None):
        folder = self.repo / "changes" / name
        folder.mkdir()
        (folder / "apply.sh").write_text(f"#!/usr/bin/env bash\n# {name} for a test\nset -euo pipefail\n{body}\n")
        if revert:
            (folder / "revert.sh").write_text(f"#!/usr/bin/env bash\nset -euo pipefail\n{revert}\n")

    def round(self):
        self.service.loop.round()

    def ask(self, user="claude", admin=False, **request):
        """One message on the socket, as this user."""
        here, there = socket.socketpair()
        with here, there:
            here.sendall(json.dumps(request).encode() + b"\n")
            self.service.requests.serve(there, Peer(user, admin))
            return json.loads(here.makefile().readline())

    def do(self, action, *args, reason="for a test", **who):
        return self.ask(cmd="instant", action=action, args=list(args), reason=reason, **who)

    def log(self, kind=None):
        path = self.root / "changes.jsonl"
        entries = [json.loads(line) for line in path.read_text().splitlines()] if path.exists() else []
        return [entry for entry in entries if kind in (None, entry["kind"])]
