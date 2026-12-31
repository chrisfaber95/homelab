from ..errors import Refused
from ..firewall import parse_port
from .action import InstantAction

PROTECTED_PORTS = {22}


class PortAction(InstantAction):
    """A port on the tailnet. Only rules this program made can be closed."""
    name = "port"

    def __init__(self, firewall):
        self._firewall = firewall

    def accepts(self, args):
        return len(args) == 2

    def perform(self, args):
        verb, (port, protocol) = args[0], parse_port(args[1])
        if port in PROTECTED_PORTS:
            raise Refused(f"poort {port} is beschermd (SSH): alleen via een PR")
        if verb == "open":
            self._firewall.open(port, protocol)
            return f"{port}/{protocol} open op tailscale0", True
        if verb == "close":
            if not self._firewall.is_ours(port, protocol):
                raise Refused(f"{port}/{protocol}: er is geen regel van homelab-admin om te sluiten "
                              "(andere regels alleen via een PR)")
            self._firewall.close(port, protocol)
            return f"{port}/{protocol} dicht op tailscale0", True
        raise Refused(f"port {verb}: alleen open of close")
