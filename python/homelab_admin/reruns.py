"""Install scripts (scripts/ in the repo): run again after a merge that changes them or what they install."""
import logging
import pwd
import re
from dataclasses import dataclass
from pathlib import Path

from homelab_shared.clock import now

from .hashing import tree_hash
from .safety_net import Job

STATE = "scripts"
PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
LINE_RE = re.compile(r"^# homelab-rerun: (root|claude|manual)((?: \S+)*)\s*$")

log = logging.getLogger(__name__)


@dataclass(frozen=True)
class RerunLine:
    """`# homelab-rerun: <root|claude|manual> <path>...` in the head of a script: the account it runs as and the repo
    paths it installs (the script itself always counts). A merge that changes one of them is the approval to run it
    again. `manual`: only a message that Chris has to run it. A script without the line is never touched."""
    account: str
    paths: list

    @classmethod
    def of(cls, script, repo):
        for line in script.read_text().splitlines()[1:20]:
            found = LINE_RE.match(line)
            if found:
                return cls(found.group(1), [script] + [repo / path for path in found.group(2).split()])
        return None

    def stays_in(self, repo):
        return all(path.resolve().is_relative_to(repo.resolve()) for path in self.paths)


class ScriptRerunner:
    def __init__(self, repo, sudo_user, store, net, confirmations, lock, reporter):
        self._repo, self._sudo_user, self._store = repo, sudo_user, store
        self._net, self._confirmations, self._lock, self._reporter = net, confirmations, lock, reporter

    def run_changed(self):
        """One at a time. Nothing new while a confirmation is open."""
        if self._confirmations.waiting():
            return
        self._report_interrupted()
        for script in sorted((self._repo / "scripts").glob("[0-9]*.sh")):
            line = RerunLine.of(script, self._repo)
            if not line:
                continue
            if not line.stays_in(self._repo):
                log.info("%s: homelab-rerun points outside the repo; skipped", script.name)
                continue
            self._check(script, line)
            if self._confirmations.waiting():
                return

    def _report_interrupted(self):
        """Still marked as running: homelab-admin stopped during that run. Not again until its inputs change."""
        for name, item in self._store.load(STATE, {}).items():
            if item.get("running"):
                self._remember(name, {**item, "running": False, "ok": False})
                self._reporter.interrupted(self._repo / "scripts" / name)

    def _check(self, script, line):
        digest, before = tree_hash(self._repo, line.paths), self._store.load(STATE, {}).get(script.name)
        if before and before["sha256"] == digest:
            return
        entry = {"sha256": digest, "at": now(), "ok": True}
        if before is None:
            self._remember(script.name, {**entry, "baseline": True})  # the first time: assume Chris ran it
        elif line.account == "manual":
            self._reporter.needs_chris(script)
            self._remember(script.name, {**entry, "manual": True})
        else:
            self._remember(script.name, {**entry, "ok": False, "running": True})
            self._remember(script.name, {**entry, "ok": self._run(script, line.account)})

    def _run(self, script, account):
        command, env = script_command(script, account, self._sudo_user)
        job = Job(f"script-{script.stem}", "script", f"{script.name} again after a merge (as {account})", command, env)
        with self._lock:
            ok = self._net.run(job)
        if ok and job.id not in self._confirmations.waiting():
            self._reporter.ran(script, account)
        return ok

    def _remember(self, name, entry):
        self._store.save(STATE, {**self._store.load(STATE, {}), name: entry})


class RerunReporter:
    """What the log and Chris's phone get to hear about the install scripts."""

    def __init__(self, change_log, notifier):
        self._log, self._notifier = change_log, notifier

    def ran(self, script, account):
        self._notifier.send(f"{script.name} ran",
                            f"After a merge, as {account}. Health check: see homelab-admin changes.", priority=2)

    def needs_chris(self, script):
        how = f"sudo bash {script}"
        self._log.record(kind="script", change=script.name, summary="needs a manual run", ok=True, result=how)
        self._notifier.send(f"Run {script.name} yourself", f"A merge changed {script.name} or what it installs; this "
                            f"script is not run automatically.\n{how}", priority=3)

    def interrupted(self, script):
        self._log.record(kind="script", change=f"script-{script.stem}", summary=f"{script.name} was interrupted",
                         ok=False, result="homelab-admin stopped during the run; run it yourself or change it again")
        self._notifier.send(f"{script.name} was interrupted",
                            f"homelab-admin stopped while it ran.\nsudo bash {script}", priority=4)


def script_command(script, account, sudo_user):
    """Returns (command, environment)."""
    if account == "root":
        # SUDO_USER as if the user ran it with sudo: the scripts check things as that user at the end.
        # HOMELAB_RERUN: the script must not restart homelab-admin (that kills the run); see program_version.py.
        return ["bash", str(script)], {"PATH": PATH, "HOME": "/root", "SUDO_USER": sudo_user, "HOMELAB_RERUN": "1"}
    user = pwd.getpwnam(account)
    home, runtime = Path(user.pw_dir), f"/run/user/{user.pw_uid}"
    return ["runuser", "-u", account, "--", "env", f"HOME={home}", f"USER={account}", f"LOGNAME={account}",
            f"PATH={home}/.local/bin:{PATH}", f"XDG_RUNTIME_DIR={runtime}",
            f"DBUS_SESSION_BUS_ADDRESS=unix:path={runtime}/bus", "HOMELAB_RERUN=1", "bash", str(script)], {"PATH": PATH}
