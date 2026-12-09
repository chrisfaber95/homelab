"""bin/homelab-voice-check (H-034): the script is run for real against a small local HTTP server standing in for the
inbox (the real deployed routes are only reachable on the box). Checks which call fails, the exit code, and that the
run leaves no file behind. Run: python3 -m unittest tests.test_voice_check"""
import hashlib
import http.server
import json
import os
import subprocess
import tempfile
import threading
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent.parent / "bin" / "homelab-voice-check"
WAV = b"RIFF" + b"\0" * 400


class Handler(http.server.BaseHTTPRequestHandler):
    routes = {}
    seen = []
    posts = []
    posted = threading.Event()
    stream = "ok"        # ok: the event arrives; silent: it never does; down: the stream answers 503
    post_status = 200

    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        Handler.posts.append((self.path, self.headers.get("X-Inbox-Facade"), json.loads(body)))
        self.send_response(Handler.post_status)
        self.send_header("Content-Length", "2")
        self.end_headers()
        self.wfile.write(b"{}")
        Handler.posted.set()

    def announcement_stream(self):
        """The announcement stream: a snapshot, then (once the fake event was posted) an update that names it."""
        if Handler.stream == "down":
            self.send_response(503)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        self.wfile.write(b"retry: 3000\n\nevent: snapshot\ndata: {\"announcements\":[]}\n\n")
        self.wfile.flush()
        if Handler.posted.wait(8) and Handler.stream == "ok":
            eid = Handler.posts[-1][2]["id"]
            ann = {"id": "a1", "test": True, "events": ["test:" + eid]}
            self.wfile.write(b"event: update\nid: a1\ndata: " + json.dumps(ann).encode() + b"\n\n")
            self.wfile.flush()
        else:
            self.wfile.write(b": keep-alive\n\n")
            self.wfile.flush()
            Handler.posted.wait(4)

    def do_GET(self):
        Handler.seen.append((self.path, self.headers.get("X-Homelab-Client")))
        if self.path == "/api/announcements/stream":
            return self.announcement_stream()
        status, ctype, body = Handler.routes.get(self.path, (404, "application/json", b'{"error":"nope"}'))
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


def good_routes():
    voices = {"voices": [{"id": "en_US-a"}, {"id": "en_GB-b"}, {"id": "en_GB-c"}, {"id": "kokoro-af_heart"}]}
    routes = {
        "/api/voice/state": (200, "application/json", b'{"enabled": true, "voice": null}'),
        "/api/voice/voices": (200, "application/json", json.dumps(voices).encode()),
    }
    for v in voices["voices"]:
        routes[f"/api/voice/voices/{v['id']}/sample"] = (200, "audio/wav", WAV)
    return routes


class VoiceCheck(unittest.TestCase):
    def setUp(self):
        Handler.seen = []
        Handler.posts = []
        Handler.posted = threading.Event()
        Handler.stream, Handler.post_status = "ok", 200
        self.secret = Path(tempfile.mkdtemp()) / "secret"
        self.secret.write_text("s3cret\n")
        self.addCleanup(lambda: (self.secret.unlink(), self.secret.parent.rmdir()))
        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.shutdown)
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        # the pinned Kokoro files (call 3b): tiny stand-ins and a config that pins their sha256
        self.kokoro = tempfile.TemporaryDirectory()
        self.addCleanup(self.kokoro.cleanup)
        kdir = Path(self.kokoro.name)
        for name in ("model.onnx", "voices.bin"):
            (kdir / name).write_bytes(b"stand-in " + name.encode())
        sha = lambda n: hashlib.sha256((kdir / n).read_bytes()).hexdigest()
        self.voice_config = kdir / "voice.json"
        self.voice_config.write_text(json.dumps({"tts": {"kokoro": {
            "model_file": "model.onnx", "model_sha256": sha("model.onnx"),
            "voices_file": "voices.bin", "voices_sha256": sha("voices.bin")}}}))

    def run_check(self, routes, *args):
        Handler.routes = routes
        env = {**os.environ, "VOICE_CHECK_BASE": f"http://127.0.0.1:{self.server.server_port}",
               "VOICE_CHECK_OWNER": "chris@example.com",
               "VOICE_CHECK_BACKEND_URL": f"http://127.0.0.1:{self.server.server_port}",
               "VOICE_CHECK_SECRET_FILE": str(self.secret), "VOICE_CHECK_OWN": "0",
               "VOICE_CHECK_CONFIG": str(self.voice_config), "VOICE_CHECK_KOKORO_DIR": self.kokoro.name, "VOICE_CHECK_EVENT_WAIT": "6", "TMPDIR": self.tmp.name, "VOICE_CHECK_TIMEOUT": "10"}
        before = set(os.listdir(self.tmp.name))
        p = subprocess.run([str(SCRIPT), *args], capture_output=True, text=True, env=env, cwd=self.tmp.name, timeout=60)
        self.assertEqual(set(os.listdir(self.tmp.name)), before, "the check left a file behind")
        return p

    def test_kokoro_pass(self):
        p = self.run_check(good_routes())
        self.assertRegex(p.stdout, r"PASS kokoro .*1 Kokoro voices listed")
        self.assertIn("PASS sample:kokoro-af_heart", p.stdout)

    def test_kokoro_missing_from_the_list_fails(self):
        r = good_routes()
        r["/api/voice/voices"] = (200, "application/json", json.dumps({"voices": [{"id": "en_US-a"}]}).encode())
        p = self.run_check(r)
        self.assertEqual(p.returncode, 1)
        self.assertRegex(p.stdout, r"FAIL kokoro .*no kokoro-\* voice")

    def test_kokoro_file_not_the_pinned_one_fails(self):
        (Path(self.kokoro.name) / "model.onnx").write_bytes(b"swapped")
        p = self.run_check(good_routes())
        self.assertEqual(p.returncode, 1)
        self.assertRegex(p.stdout, r"FAIL kokoro .*model.onnx")

    def test_all_pass(self):
        p = self.run_check(good_routes())
        self.assertEqual(p.returncode, 0, p.stdout)
        self.assertIn("voice check passed (8 calls)", p.stdout)
        self.assertIn(("/api/voice/state", "kitt"), Handler.seen)

    def test_a_fake_event_is_sent_and_seen_on_kitts_stream(self):
        p = self.run_check(good_routes())
        self.assertEqual(p.returncode, 0, p.stdout)
        self.assertRegex(p.stdout, r"PASS event-stream .*voice-check-.* sent and seen on /api/announcements/stream")
        path, secret, body = Handler.posts[0]
        self.assertEqual((path, secret, body["kind"]), ("/internal/events/fake", "s3cret", "deploy_ok"))
        self.assertTrue(body["payload"]["flush"], "the check must not wait for the 2-minute window")
        self.assertIn(("/api/announcements/stream", "kitt"), Handler.seen)

    def test_an_event_that_never_arrives_on_the_stream_fails(self):
        Handler.stream = "silent"
        p = self.run_check(good_routes())
        self.assertEqual(p.returncode, 1)
        self.assertRegex(p.stdout, r"FAIL event-stream .*did not arrive")
        self.assertIn("PASS sample:en_US-a", p.stdout)

    def test_a_stream_that_does_not_answer_fails_without_sending_an_event(self):
        Handler.stream = "down"
        p = self.run_check(good_routes())
        self.assertEqual(p.returncode, 1)
        self.assertRegex(p.stdout, r"FAIL event-stream .*no snapshot")
        self.assertEqual(Handler.posts, [])

    def test_a_refused_fake_event_is_named(self):
        Handler.post_status = 403
        p = self.run_check(good_routes())
        self.assertEqual(p.returncode, 1)
        self.assertRegex(p.stdout, r"FAIL event-stream .*fake: HTTP 403")

    def test_without_the_secret_the_event_check_fails_plainly(self):
        self.secret.unlink()
        p = self.run_check(good_routes())
        self.assertEqual(p.returncode, 1)
        self.assertRegex(p.stdout, r"FAIL event-stream .*cannot read the facade secret")
        self.secret.write_text("x")

    def test_state_refused_is_named(self):
        r = good_routes()
        r["/api/voice/state"] = (403, "application/json", b'{"error":"refused: not from kitt\'s service account"}')
        p = self.run_check(r)
        self.assertEqual(p.returncode, 1)
        self.assertRegex(p.stdout, r"FAIL kitt-voice-state .*HTTP 403.*not from kitt's service account")
        self.assertIn("PASS voice-list", p.stdout)

    def test_sample_that_is_not_audio_fails(self):
        r = good_routes()
        r["/api/voice/voices/en_GB-b/sample"] = (200, "application/json", b'{"error":"upstream"}')
        r["/api/voice/voices/en_GB-c/sample"] = (502, "audio/wav", WAV)
        p = self.run_check(r)
        self.assertEqual(p.returncode, 1)
        self.assertIn("FAIL sample:en_GB-b", p.stdout)
        self.assertIn("FAIL sample:en_GB-c", p.stdout)
        self.assertIn("PASS sample:en_US-a", p.stdout)

    def test_unreachable_list_and_empty_list_fail(self):
        r = good_routes()
        r["/api/voice/voices"] = (200, "application/json", b'{"reachable": false, "voices": []}')
        p = self.run_check(r)
        self.assertEqual(p.returncode, 1)
        self.assertIn("FAIL voice-list", p.stdout)

    def test_nothing_listening_fails_without_a_file(self):
        self.server.shutdown()
        self.server.server_close()
        p = self.run_check({})
        self.assertEqual(p.returncode, 1)
        self.assertIn("FAIL kitt-voice-state", p.stdout)

    def run_wait(self, started, jar_age):
        """--wait with the backend started at `started` (a date) and the jar written `jar_age` s ago (a start at
        the epoch counts as 'long ago'). The stub systemctl and jar live outside the checked directory."""
        stub_dir = tempfile.TemporaryDirectory()
        self.addCleanup(stub_dir.cleanup)
        sysctl = Path(stub_dir.name) / "systemctl"
        sysctl.write_text(f"#!/bin/sh\necho '{started}'\n")
        sysctl.chmod(0o755)
        jar = Path(stub_dir.name) / "inbox-backend.jar"
        jar.write_bytes(b"jar")
        old = jar.stat().st_mtime - jar_age
        os.utime(jar, (old, old))
        os.environ["VOICE_CHECK_SYSTEMCTL"] = str(sysctl)
        os.environ["VOICE_CHECK_BACKEND_JAR"] = str(jar)
        os.environ["VOICE_CHECK_VOICE_URL"] = f"http://127.0.0.1:{self.server.server_port}"
        self.addCleanup(lambda: [os.environ.pop(k, None) for k in (
            "VOICE_CHECK_SYSTEMCTL", "VOICE_CHECK_BACKEND_JAR", "VOICE_CHECK_VOICE_URL")])
        routes = good_routes()
        routes["/health"] = (200, "application/json", b"{}")
        routes["/api/backend/health"] = (200, "application/json", b"{}")
        return self.run_check(routes, "--wait", "4")

    def test_wait_passes_when_the_backend_started_after_the_jar(self):
        p = self.run_wait("Mon 2026-12-07 10:44:50 UTC", jar_age=10_000_000)
        self.assertEqual(p.returncode, 0, p.stdout)
        self.assertIn("PASS backend-current", p.stdout)

    def test_wait_fails_while_the_backend_still_runs_the_old_jar(self):
        # started in 2020, the jar was written just now: the restart has not happened (or was postponed)
        p = self.run_wait("Wed 2020-01-01 00:00:00 UTC", jar_age=0)
        self.assertEqual(p.returncode, 1, p.stdout)
        self.assertIn("FAIL backend-current", p.stdout)
        self.assertIn("old jar", p.stdout)

    def test_without_wait_the_backend_age_is_not_judged(self):
        p = self.run_check(good_routes())
        self.assertNotIn("backend-current", p.stdout)

    def test_json_output(self):
        p = self.run_check(good_routes(), "--json")
        out = json.loads(p.stdout)
        self.assertTrue(out["ok"])
        self.assertEqual(len(out["calls"]), 8)


if __name__ == "__main__":
    unittest.main()
