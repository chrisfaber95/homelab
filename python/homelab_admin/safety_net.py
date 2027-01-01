"""Runs something from the repo as root with a way back."""
import logging
from dataclasses import dataclass, field

log = logging.getLogger(__name__)


@dataclass(frozen=True)
class Job:
    id: str
    kind: str  # the kind of its line in the change log
    summary: str
    command: list
    env: dict = field(default_factory=dict)


class SafetyNet:
    """A snapshot before; the old configuration back when the job fails or the box becomes unreachable; a request to
    confirm when the firewall, network or SSH changed."""

    def __init__(self, machine, snapshots, confirmations, health, change_log):
        self._runner, self._reachability, self._notifier = machine.runner, machine.reachability, machine.notifier
        self._snapshots, self._confirmations = snapshots, confirmations
        self._health, self._log = health, change_log

    def run(self, job):
        """Returns whether it went well; the result is in the change log."""
        snapshot = self._snapshots.of(job.id)
        snapshot.take()
        log.info("%s: toepassen (%s)", job.id, job.summary)
        code, output = self._runner.run_in_test_mode_too(job.command, env=job.env, check=False)
        network = bool(snapshot.changed())
        ok, result = code == 0, " | ".join(output.splitlines()[-5:])
        if not ok:
            result = self._failed(job, result, snapshot if network else None)
        elif network:
            ok, result = self._network_changed(job, snapshot)
        self._log.record(kind=job.kind, change=job.id, summary=job.summary, ok=ok, network=network, result=result,
                         **self._health.after_change())
        return ok

    def _failed(self, job, result, snapshot):
        if snapshot:
            errors = snapshot.restore(revert=False)
            result += "; teruggezet" + (f" ({'; '.join(errors)})" if errors else "")
        self._notifier.send(f"Change {job.id} failed", f"{job.summary}\n{result[-400:]}", priority=4)
        return result

    def _network_changed(self, job, snapshot):
        problem = self._reachability.problem()
        if not problem:
            return True, f"wacht op bevestiging tot {self._confirmations.ask(job.id, job.summary)}"
        errors = snapshot.restore(revert=True)
        self._notifier.send(f"Change {job.id} rolled back",
                            f"{job.summary}\n{problem}. The previous configuration is back.", priority=5)
        return False, f"teruggedraaid: {problem}" + (f" ({'; '.join(errors)})" if errors else "")
