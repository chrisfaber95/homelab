"""What the Python programs share (HL-16): settings, state files, phone messages and the tailnet check.
Run: python3 -m unittest discover -s tests"""
import json
import shutil
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "python"))

from homelab_shared.json_file import read_json, write_json  # noqa: E402
from homelab_shared.ntfy import Notifier  # noqa: E402
from homelab_shared.settings import read_settings  # noqa: E402
from homelab_shared.tailnet import client_allowed, on_tailnet  # noqa: E402


class Folder(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp(prefix="shared-"))
        self.addCleanup(shutil.rmtree, self.root, ignore_errors=True)


class Settings(Folder):
    def test_later_file_wins_and_the_environment_replaces_what_a_file_sets(self):
        first, second = self.root / "a.conf", self.root / "b.conf"
        first.write_text('# comment\nPORT=1\nNAME="a b"\n\nLINK=x=y\nnothing\n')
        second.write_text("PORT = 2\n")
        settings = read_settings(first, second, self.root / "missing.conf", env={"NAME": "test", "HOME": "/root"})
        self.assertEqual(settings, {"PORT": "2", "NAME": "test", "LINK": "x=y"})


class JsonFile(Folder):
    def test_comes_back_with_the_asked_rights_and_leaves_nothing_behind(self):
        path = self.root / "new" / "state.json"
        write_json(path, {"text": "één"}, mode=0o644)
        self.assertEqual(read_json(path, None), {"text": "één"})
        self.assertEqual(path.stat().st_mode & 0o777, 0o644)
        self.assertEqual(list(path.parent.iterdir()), [path])

    def test_missing_or_broken_file_gives_the_default(self):
        (self.root / "broken.json").write_text("{")
        for name in ("broken.json", "missing.json"):
            self.assertEqual(read_json(self.root / name, {"a": 1}), {"a": 1})


class PhoneMessage(Folder):
    def setUp(self):
        super().setUp()
        self.token, self.problems, self.got = self.root / "token", [], []
        self.token.write_text("secret\n")
        test = self

        class Ntfy(BaseHTTPRequestHandler):
            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                test.got.append((self.headers["Authorization"], body))
                self.send_response(200)
                self.end_headers()

            def log_message(self, *args):
                pass

        server = HTTPServer(("127.0.0.1", 0), Ntfy)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        self.notifier = Notifier(server.server_port, "homelab", self.token, "computer", self.problems.append)

    def test_message_arrives(self):
        self.assertTrue(self.notifier.send("Title – één", "text", click="http://x", priority=4))
        self.assertTrue(self.notifier.send("again", "text", tag="warning"))
        (login, first), (_, second) = self.got
        self.assertEqual(login, "Bearer secret")
        self.assertEqual(first, {"topic": "homelab", "title": "Title – één", "message": "text", "priority": 4,
                                 "tags": ["computer"], "click": "http://x"})
        self.assertEqual((second["priority"], second["tags"]), (3, ["warning"]))
        self.assertEqual(self.problems, [])

    def test_no_token_or_no_ntfy_is_reported_and_never_raises(self):
        self.token.unlink()
        self.assertFalse(self.notifier.send("Title", "text"))
        self.token.write_text("secret")
        self.assertFalse(Notifier(1, "homelab", self.token, "computer", self.problems.append).send("Title", "text"))
        self.assertEqual(len(self.problems), 2)
        self.assertTrue(all("message not sent" in problem and "Title" in problem for problem in self.problems))


class Tailnet(unittest.TestCase):
    def test_only_loopback_and_the_tailnet(self):
        for ip in ("127.0.0.1", "::1", "100.85.70.34", "::ffff:100.64.0.1", "fd7a:115c:a1e0::1"):
            self.assertTrue(client_allowed(ip), ip)
        for ip in ("192.168.1.20", "8.8.8.8", "::ffff:10.0.0.5", "100.128.0.1", "fd00::1"):
            self.assertFalse(client_allowed(ip), ip)

    def test_the_box_itself_is_not_another_device(self):
        for ip in ("127.0.0.1", "127.0.0.2", "::ffff:127.0.0.1", "::1"):
            self.assertFalse(on_tailnet(ip), ip)


if __name__ == "__main__":
    unittest.main()
