"""The firewall (ufw), only for ports on the tailnet."""
import re

from .errors import Refused

COMMENT = "homelab-admin"  # marks the rules this program made; it closes no others


def parse_port(spec):
    """8150 or 8150/udp, as (port, protocol)."""
    found = re.fullmatch(r"(\d{1,5})(?:/(tcp|udp))?", spec)
    if not found or not 1 <= int(found.group(1)) <= 65535:
        raise Refused(f"ongeldige poort {spec!r} (bijvoorbeeld 8150 of 8150/udp)")
    return int(found.group(1)), found.group(2) or "tcp"


class Firewall:
    def __init__(self, runner):
        self._runner = runner

    def is_open(self, port, protocol):
        return any(self._rules(port, protocol))

    def is_ours(self, port, protocol):
        return any(f"# {COMMENT}" in rule for rule in self._rules(port, protocol))

    def open(self, port, protocol):
        self._runner.run(["ufw", "allow", *self._rule(port, protocol), "comment", COMMENT])

    def close(self, port, protocol):
        self._runner.run(["ufw", "delete", "allow", *self._rule(port, protocol)])

    def _rules(self, port, protocol):
        _, status = self._runner.run(["ufw", "status"], check=False)
        start = re.compile(rf"^{port}/{protocol} on tailscale0\s+ALLOW")
        return [line for line in status.splitlines() if start.match(line)]

    @staticmethod
    def _rule(port, protocol):
        return ["in", "on", "tailscale0", "to", "any", "port", str(port), "proto", protocol]
