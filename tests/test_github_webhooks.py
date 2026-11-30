"""scripts/30-github-webhooks.sh (H-030): creates the hook on every repo of repos.conf (once per repo, also when a repo is
listed twice), changes nothing on a second run, repairs a drifted hook, re-sends a rotated secret, never prints the secret.
A fake GitHub API on an ephemeral localhost port. Run: python3 -m unittest discover -s tests"""
import json
import os
import re
import subprocess
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPT = ROOT / "scripts" / "30-github-webhooks.sh"
URL = "https://box.example.ts.net/github-webhook"


class FakeGitHub(BaseHTTPRequestHandler):
    hooks = {}   # "owner/repo" -> list of hook dicts
    calls = []   # (method, path)
    auth = set()

    def log_message(self, *a):
        pass

    def _send(self, code, obj):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _handle(self, method):
        FakeGitHub.auth.add(self.headers.get("Authorization"))
        FakeGitHub.calls.append((method, self.path.split("?")[0]))
        n = int(self.headers.get("Content-Length") or 0)
        data = json.loads(self.rfile.read(n)) if n else {}
        m = re.match(r"/repos/([^/]+/[^/]+)/hooks(?:/(\d+))?", self.path)
        repo, hid = m.group(1), m.group(2)
        hooks = FakeGitHub.hooks.setdefault(repo, [])
        if method == "GET":
            return self._send(200, [dict(h, config=dict(h["config"], secret="********")) for h in hooks])
        if method == "POST":
            hook = dict(data, id=len(hooks) + 1)
            hooks.append(hook)
            return self._send(201, hook)
        hook = next(h for h in hooks if h["id"] == int(hid))
        hook.update({k: v for k, v in data.items() if k != "config"})
        hook["config"] = dict(hook["config"], **data.get("config", {}))
        return self._send(200, hook)

    do_GET = lambda self: self._handle("GET")
    do_POST = lambda self: self._handle("POST")
    do_PATCH = lambda self: self._handle("PATCH")


class GithubWebhooksTest(unittest.TestCase):
    def setUp(self):
        FakeGitHub.hooks, FakeGitHub.calls, FakeGitHub.auth = {}, [], set()
        self.srv = HTTPServer(("127.0.0.1", 0), FakeGitHub)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.tmp = Path(tempfile.mkdtemp())
        (self.tmp / "secret").write_text("s3cret-value-not-real\n")
        (self.tmp / "token").write_text("tok-not-real\n")
        (self.tmp / "repos.conf").write_text(
            "# c\nhomelab chrisfaber95/homelab sync\nhomeassistant chrisfaber95/homelab compose\n"
            "app owner/App service  # trailing\n")

    def tearDown(self):
        self.srv.shutdown()
        self.srv.server_close()

    def run_script(self):
        env = dict(os.environ, WEBHOOK_TEST="1", WEBHOOK_URL=URL, GITHUB_API=f"http://127.0.0.1:{self.srv.server_port}",
                   WEBHOOK_SECRET_FILE=str(self.tmp / "secret"), GITHUB_WEBHOOK_TOKEN_FILE=str(self.tmp / "token"),
                   REPOS_CONF=str(self.tmp / "repos.conf"), STATE_FILE=str(self.tmp / "state"))
        r = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True, timeout=60)
        self.assertNotIn("s3cret-value-not-real", r.stdout + r.stderr)
        self.assertNotIn("tok-not-real", r.stdout + r.stderr)
        return r

    def writes(self):
        return [c for c in FakeGitHub.calls if c[0] != "GET"]

    def test_creates_then_nothing(self):
        r = self.run_script()
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(sorted(FakeGitHub.hooks), ["chrisfaber95/homelab", "owner/App"])
        for hooks in FakeGitHub.hooks.values():
            self.assertEqual(len(hooks), 1)
            h = hooks[0]
            self.assertEqual((h["config"]["url"], h["config"]["content_type"]), (URL, "json"))
            self.assertEqual(h["config"]["secret"], "s3cret-value-not-real")
            self.assertEqual(sorted(h["events"]), ["push", "workflow_run"])
        self.assertEqual(FakeGitHub.auth, {"Bearer tok-not-real"})
        FakeGitHub.calls.clear()
        r = self.run_script()
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(self.writes(), [])

    def test_repairs_drift_and_rotated_secret(self):
        self.run_script()
        FakeGitHub.hooks["owner/App"][0]["events"] = ["push"]
        FakeGitHub.calls.clear()
        self.run_script()
        self.assertEqual(self.writes(), [("PATCH", "/repos/owner/App/hooks/1")])
        self.assertEqual(sorted(FakeGitHub.hooks["owner/App"][0]["events"]), ["push", "workflow_run"])
        (self.tmp / "secret").write_text("rotated-not-real\n")
        FakeGitHub.calls.clear()
        self.run_script()
        self.assertEqual(len(self.writes()), 2)
        self.assertEqual(FakeGitHub.hooks["owner/App"][0]["config"]["secret"], "rotated-not-real")

    def test_missing_token_fails(self):
        (self.tmp / "token").unlink()
        self.assertNotEqual(self.run_script().returncode, 0)
        self.assertEqual(FakeGitHub.calls, [])


if __name__ == "__main__":
    unittest.main()
