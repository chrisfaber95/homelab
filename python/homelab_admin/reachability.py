"""Can Chris still get in? What the box can see of that itself."""
import json


class Reachability:
    def __init__(self, runner, firewall):
        self._runner, self._firewall = runner, firewall

    def problem(self):
        """What is wrong, or None: Tailscale is connected, its SSH rule is there and something listens on port 22."""
        _, status = self._runner.run(["tailscale", "status", "--json"], check=False)
        try:
            if json.loads(status).get("BackendState") != "Running":
                return "Tailscale is niet verbonden"
        except ValueError:
            return "tailscale status faalt"
        if not self._firewall.is_open(22, "tcp"):
            return "de ufw-regel voor SSH op tailscale0 is weg"
        if ":22 " not in self._runner.run(["ss", "-Htln"], check=False)[1]:
            return "niets luistert op poort 22"
        return None
