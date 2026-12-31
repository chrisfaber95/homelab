"""Serving HTTP to the tailnet only. ufw already blocks the LAN; the check on the client is the second layer."""
import ipaddress
import socket
from http.server import ThreadingHTTPServer

ALLOWED_NETS = [ipaddress.ip_network(net) for net in
                ("127.0.0.0/8", "::1/128", "100.64.0.0/10", "fd7a:115c:a1e0::/48")]


def client_allowed(ip):
    """Loopback or the tailnet."""
    address = ipaddress.ip_address(ip.removeprefix("::ffff:"))
    return any(address in net for net in ALLOWED_NETS)


class TailnetServer(ThreadingHTTPServer):
    """On IPv4 and IPv6: MagicDNS also gives an IPv6 address, and a client that tries that first must not hang."""
    address_family = socket.AF_INET6
    daemon_threads = True

    def server_bind(self):
        self.socket.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 0)
        super().server_bind()
