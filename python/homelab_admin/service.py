"""The service: puts the parts together and starts them."""
import logging
import threading

from homelab_shared.ci_gate import CiGate
from homelab_shared.github import GitHubApi

from .actions.apt import Apt
from .actions.package import PackageAction
from .actions.port import PortAction
from .actions.security_updates import SecurityUpdateAction
from .actions.service import ServiceAction
from .approved_main import ApprovedMain
from .change_log import ChangeLog
from .changes import ChangeApplier
from .clone import Clone
from .confirm_button import ConfirmButtons
from .confirm_desk import ConfirmDesk
from .confirm_server import ConfirmServer
from .confirmations import Confirmations
from .daily_summary import DailySummary
from .direct_path import DirectPath
from .health import HealthCheck
from .loop import Loop
from .machine_list import MachineList, MachineReconciler
from .pull_requests import PullRequestNotifier
from .requests import RequestHandler
from .reruns import RerunReporter, ScriptRerunner
from .safety_net import SafetyNet
from .snapshot import Snapshots
from .socket_server import SocketServer
from .ssh_keys import SshKeyRequests
from .state import StateStore
from .status_report import StatusReport

log = logging.getLogger(__name__)


class AdminService:
    def __init__(self, config, machine, version, github=None):
        self._config, self._runner = config, machine.runner
        github = github or GitHubApi(config.token_file, config.github_api, "homelab-admin")
        store, change_log, lock = StateStore(config.state_dir), ChangeLog(config.log_file), threading.Lock()
        health = HealthCheck(machine.runner, machine.notifier)
        clone = Clone(config.repo_dir, config.token_file, config.git_home, machine.runner)
        main = ApprovedMain(config.homelab_repo, CiGate(github.get, strict=True), clone.git, store, change_log.record,
                            machine.notifier.send)
        machine_list = MachineList(clone.folder / "config" / "machine.conf")
        apt = Apt(machine.runner)
        packages, ports = PackageAction(apt), PortAction(machine.firewall)
        actions = [ServiceAction(machine.runner), packages, ports, SecurityUpdateAction(apt)]

        buttons = ConfirmButtons(config.tailnet_name, config.confirm_port, config.confirm_seconds)
        changes_folder = clone.folder / "changes"
        snapshots = Snapshots(config.state_dir / "snapshots", config.snap_paths, changes_folder, machine.runner)
        confirmations = Confirmations(store, change_log, machine.notifier, health, buttons, snapshots, lock)
        key_requests = SshKeyRequests(config.ssh_key_user, machine, store, change_log, buttons, lock)
        net = SafetyNet(machine, snapshots, confirmations, health, change_log)
        self.desk = ConfirmDesk(confirmations, key_requests)

        self.requests = RequestHandler(DirectPath(actions, lock, health, change_log), key_requests, self.desk, main,
                                       StatusReport(store, main, confirmations, key_requests, machine_list, change_log),
                                       change_log)
        steps = [
            MachineReconciler(machine_list, packages, ports, machine.firewall, store, change_log, lock).reconcile,
            ChangeApplier(changes_folder, store, net, confirmations, lock).apply_new,
            ScriptRerunner(clone.folder, config.ssh_key_user, store, net, confirmations, lock,
                           RerunReporter(change_log, machine.notifier)).run_changed,
            PullRequestNotifier(config.homelab_repo, github, store, machine.notifier).notify_new,
            DailySummary(config.summary_hour, config.monitor_dir / "checks.json", store, change_log, machine_list, apt,
                         machine.notifier).send_when_due]
        self.loop = Loop([main.sync, *steps] if config.fetch else steps, self.desk.check_deadlines, store, version,
                         config.poll_seconds)

    def serve(self):
        self._config.state_dir.mkdir(parents=True, exist_ok=True)
        self._config.state_dir.chmod(0o700)  # the snapshots also hold the SSH host keys
        socket_server = SocketServer(self._config.socket, self.requests)
        threading.Thread(target=self.loop.run, daemon=True).start()
        _, own = self._runner.run_in_test_mode_too(["tailscale", "ip"], check=False)
        confirm_server = ConfirmServer(self._config.confirm_port, self.desk, own.split())
        threading.Thread(target=confirm_server.serve_forever, daemon=True).start()
        log.info("homelab-admin: socket %s, bevestig-knop op poort %s", self._config.socket, self._config.confirm_port)
        socket_server.serve_forever()
