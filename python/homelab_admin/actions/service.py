import re

from ..errors import Refused
from .action import InstantAction

UNIT_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9@._-]{0,99}$")
# Nothing that can touch SSH, Tailscale, the LAN or the firewall itself.
PROTECTED = {"ssh", "sshd", "tailscaled", "ufw", "systemd-networkd", "systemd-resolved", "NetworkManager",
             "networking", "dbus", "polkit", "systemd-logind", "homelab-admin", "ntfy"}
PROTECTED_PREFIXES = ("user@", "systemd-networkd", "netplan-", "dbus-")


class ServiceAction(InstantAction):
    name = "service"

    def __init__(self, runner):
        self._runner = runner

    def accepts(self, args):
        return len(args) == 2

    def perform(self, args):
        verb, unit = args[0], self._allowed_unit(*args)
        _, found = self._runner.run_in_test_mode_too(["systemctl", "show", unit, "-p", "LoadState"], check=False)
        if "LoadState=loaded" not in found:
            raise Refused(f"{unit} bestaat niet")
        self._runner.run(["systemctl", verb, unit], timeout=300)
        _, state = self._runner.run_in_test_mode_too(["systemctl", "is-active", unit], check=False)
        return f"{unit}: {verb} gedaan, nu {state or 'onbekend'}", False

    @staticmethod
    def _allowed_unit(verb, unit):
        if verb not in ("start", "stop", "restart"):
            raise Refused(f"service {verb}: alleen start, stop of restart")
        if not UNIT_RE.match(unit):
            raise Refused(f"ongeldige unitnaam {unit!r}")
        if "." not in unit:
            unit += ".service"
        if not unit.endswith(".service"):
            raise Refused("alleen .service-units")
        base = unit.removesuffix(".service")
        if base in PROTECTED or base.startswith(PROTECTED_PREFIXES):
            raise Refused(f"{unit} is beschermd (SSH, Tailscale, netwerk of firewall): alleen via een PR")
        return unit
