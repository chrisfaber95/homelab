"""bin/homelab-voice-check call 5 (H-036): kitt's own actions through the adapter's test-only scope. A stand-in adapter
plays kitt (stateful: a test permission, a log); the check must see one action, one announcement and one log entry,
remove the test permission, and leave the real switch alone. Run: python3 -m unittest tests.test_own_check"""
import http.server
import json
import os
import subprocess
import tempfile
import threading
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent.parent / "bin" / "homelab-voice-check"


class Kitt(http.server.BaseHTTPRequestHandler):
    mode = "ok"        # ok | no-route | two-entries | leaves-entry | flips-switch
    state = {}
    gates = []
    who = []           # the Tailscale identity each adapter call carried: the adapter passes it on to the box
    switch = {"enabled": False, "switch": "off"}

    def send(self, status, body):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path == "/api/own":
            body = dict(Kitt.switch)
            if Kitt.mode == "flips-switch" and Kitt.state.get("id"):
                body = {"enabled": True, "switch": "on"}
            return self.send(200, body)
        if not self.path.startswith("/v1/"):
            return self.send(404, {})
        Kitt.gates.append(self.headers.get("X-Kitt-Gate")); Kitt.who.append(self.headers.get("Tailscale-User-Login"))
        if self.path == "/v1/acting/log":
            return self.send(200, {"entries": Kitt.state.get("entries", [])})
        self.send(404, {})

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))))
        Kitt.gates.append(self.headers.get("X-Kitt-Gate")); Kitt.who.append(self.headers.get("Tailscale-User-Login"))
        if self.path != "/v1/acting/selftest" or Kitt.mode == "no-route":
            return self.send(404, {"error": "not found"})
        n = 2 if Kitt.mode == "two-entries" else 1
        Kitt.state = {"id": body["id"], "event": body["event"],
                      "entries": [{"test": True, "event": body["id"]} for _ in range(n)]}
        self.send(200, {"actions": n, "announcements": 1, "log_entries": n})

    def do_DELETE(self):
        Kitt.gates.append(self.headers.get("X-Kitt-Gate")); Kitt.who.append(self.headers.get("Tailscale-User-Login"))
        if Kitt.mode != "leaves-entry":
            Kitt.state["entries"] = []
        self.send(200, {"permission_removed": True})

    def log_message(self, *args):
        pass


class OwnCheck(unittest.TestCase):
    def setUp(self):
        Kitt.mode, Kitt.state, Kitt.gates, Kitt.who = "ok", {}, [], []
        d = Path(tempfile.mkdtemp())
        self.secret = d / "gate"
        self.secret.write_text("gate-s3cret\n")
        self.addCleanup(lambda: (self.secret.unlink(missing_ok=True), d.rmdir()))
        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Kitt)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.shutdown)

    def run_check(self):
        url = f"http://127.0.0.1:{self.server.server_port}"
        env = {**os.environ, "VOICE_CHECK_BASE": url, "VOICE_CHECK_OWN_URL": url, "VOICE_CHECK_OWNER": "chris@example.com",
               "VOICE_CHECK_GATE_SECRET_FILE": str(self.secret), "VOICE_CHECK_TIMEOUT": "10",
               # the voice and event calls have their own tests: here they fail fast and only call 5 is read
               "VOICE_CHECK_SECRET_FILE": "/nonexistent"}
        p = subprocess.run([str(SCRIPT), "--json"], capture_output=True, text=True, env=env, timeout=60)
        calls = {c["name"]: c for c in json.loads(p.stdout)["calls"]}
        return {k: v for k, v in calls.items() if k.startswith("own-")}

    def test_one_action_one_announcement_one_log_entry_and_cleanup(self):
        calls = self.run_check()
        self.assertEqual(set(calls), {"own-actions", "own-announcements", "own-log_entries", "own-log", "own-cleanup", "own-switch"})
        self.assertTrue(all(c["ok"] for c in calls.values()), calls)
        self.assertEqual(Kitt.state["entries"], [], "the test permission and its log entry must be gone")
        self.assertEqual(set(Kitt.gates), {"gate-s3cret"}, "every adapter call carries the gate secret")
        self.assertEqual(set(Kitt.who), {"chris@example.com"}, "every adapter call names the owner, or the box refuses it")

    def test_the_real_switch_stays_off(self):
        calls = self.run_check()
        self.assertTrue(calls["own-switch"]["ok"])
        self.assertIn('"enabled":false', calls["own-switch"]["detail"])

    def test_a_kitt_without_the_test_scope_fails_plainly(self):
        Kitt.mode = "no-route"
        calls = self.run_check()
        self.assertFalse(calls["own-actions"]["ok"])
        self.assertIn("no test-only scope", calls["own-actions"]["detail"])

    def test_two_actions_fail(self):
        Kitt.mode = "two-entries"
        calls = self.run_check()
        self.assertFalse(calls["own-log_entries"]["ok"])
        self.assertFalse(calls["own-log"]["ok"])
        self.assertTrue(calls["own-cleanup"]["ok"], "cleanup still runs")

    def test_a_test_entry_left_behind_fails_the_cleanup(self):
        Kitt.mode = "leaves-entry"
        self.assertFalse(self.run_check()["own-cleanup"]["ok"])

    def test_a_check_that_flips_the_switch_fails(self):
        Kitt.mode = "flips-switch"
        self.assertFalse(self.run_check()["own-switch"]["ok"])

    def test_without_the_gate_secret_nothing_is_sent(self):
        self.secret.unlink()
        calls = self.run_check()
        self.assertEqual(list(calls), ["own-actions"])
        self.assertFalse(calls["own-actions"]["ok"])
        self.assertEqual(Kitt.gates, [])


if __name__ == "__main__":
    unittest.main()
