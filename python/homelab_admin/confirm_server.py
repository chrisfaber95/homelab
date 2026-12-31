"""The Confirm button on the phone: POST /confirm/<id>/<secret>, only from another device on the tailnet."""
import ipaddress
import secrets
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TAILNET = (ipaddress.ip_network("100.64.0.0/10"), ipaddress.ip_network("fd7a:115c:a1e0::/48"))


class ConfirmServer(ThreadingHTTPServer):
    def __init__(self, port, desk, own_addresses):
        """`own_addresses`: the box itself does not count. It proves nothing, and claude is on the box."""
        super().__init__(("0.0.0.0", port), ConfirmHandler)
        self._desk, self._own = desk, {"127.0.0.1", "::1", *own_addresses}

    def answer(self, ip, path):
        """Returns (HTTP status, text)."""
        if ip in self._own or not any(ipaddress.ip_address(ip) in network for network in TAILNET):
            return 403, "alleen vanaf een ander apparaat op het tailnet"
        parts = path.strip("/").split("/")
        if len(parts) != 3 or parts[0] != "confirm":
            return 404, "onbekend"
        key = self._desk.key_of(parts[1])
        if not key or not secrets.compare_digest(key.encode(), parts[2].encode()):
            return 404, "die wijziging wacht niet op bevestiging"
        if self._desk.confirm(parts[1], f"knop ({ip})"):
            return 200, "bevestigd"
        return 500, "mislukt; zie homelab-admin changes"


class ConfirmHandler(BaseHTTPRequestHandler):
    def log_message(self, format, *args):
        pass

    def do_POST(self):
        status, text = self.server.answer(self.client_address[0].removeprefix("::ffff:"), self.path)
        data = (text + "\n").encode()
        self.send_response(status)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)
