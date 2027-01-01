"""homelab-health after every change."""


class HealthCheck:
    def __init__(self, runner, notifier):
        self._runner, self._notifier = runner, notifier

    def after_change(self):
        """Returns {"health_ok", "health_failing"} for the change log; sends a message when a check fails."""
        code, output = self._runner.run(["/usr/local/bin/homelab-health"], timeout=120, check=False)
        failing = [line for line in output.splitlines() if line.startswith("FAIL")]
        if code != 0:
            self._notifier.send("Health check fails after a change", "\n".join(failing) or output[-500:], priority=4)
        return {"health_ok": code == 0, "health_failing": failing}
