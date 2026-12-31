"""A pretend box for the tests of homelab-admin: its own folders, a fake network configuration and no root commands.

The tests drive the service as the real box does: a whole round of the loop, a message on the socket, a deadline that
passes. They don't touch its functions, so they keep their meaning when the code behind it is split up."""
import getpass
import importlib.machinery
import importlib.util
import json
import os
import shutil
import socket
import sys
import tempfile
import types
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "python"))


class RoundOver(BaseException):
    """Raised by the first pause of the loop: one round is done. Not an Exception, the loop catches those."""


def load_program(name):
    """The program bin/<name> as a fresh module, so every test gets its own settings."""
    module_name = name.replace("-", "_")
    loader = importlib.machinery.SourceFileLoader(module_name, str(ROOT / "bin" / name))
    module = importlib.util.module_from_spec(importlib.util.spec_from_loader(module_name, loader))
    loader.exec_module(module)
    return module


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
        """Start the service program; again = a restart, with the same files on disk."""
        self.admin = load_program("homelab-admin")
        self.admin.say = lambda message: None
        self.admin.notify = lambda title, message, **options: self.messages.append(title)
        self.admin.github_get = lambda path: []

    def lan(self):
        return (self.network / "lan.yaml").read_text().strip()

    def write_change(self, name, body, revert=None):
        folder = self.repo / "changes" / name
        folder.mkdir()
        (folder / "apply.sh").write_text(f"#!/usr/bin/env bash\n# {name} for a test\nset -euo pipefail\n{body}\n")
        if revert:
            (folder / "revert.sh").write_text(f"#!/usr/bin/env bash\nset -euo pipefail\n{revert}\n")

    def round(self):
        def pause(seconds):
            raise RoundOver

        # Only the program's own pauses: subprocess also uses time.sleep, when a process takes a moment to end.
        clock = types.SimpleNamespace(**{**vars(self.admin.time), "sleep": pause})
        with mock.patch.object(self.admin, "time", clock):
            try:
                self.admin.apply_loop()
            except RoundOver:
                pass

    def ask(self, user="claude", admin=False, **request):
        """One message on the socket, as this user."""
        here, there = socket.socketpair()
        with here, mock.patch.object(self.admin, "peer_user", lambda connection: (user, admin)):
            here.sendall(json.dumps(request).encode() + b"\n")
            self.admin.handle(there)
            return json.loads(here.makefile().readline())

    def do(self, action, *args, reason="for a test", **who):
        return self.ask(cmd="instant", action=action, args=list(args), reason=reason, **who)

    def log(self, kind=None):
        path = self.root / "changes.jsonl"
        entries = [json.loads(line) for line in path.read_text().splitlines()] if path.exists() else []
        return [entry for entry in entries if kind in (None, entry["kind"])]
