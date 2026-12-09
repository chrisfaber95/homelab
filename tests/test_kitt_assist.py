"""Kitt as an assistant (docs/kitt.md): bin/homelab-kitt-assist (what Claude Code gets in each mode) and
bin/homelab-kitt-door (the chat door's actions as the client kitt-assist). A fake `claude` on PATH records its arguments;
a fake inbox on loopback records the door calls. Nothing real is called.

Run: python3 -m unittest tests.test_kitt_assist
"""
import http.server
import json
import os
import subprocess
import tempfile
import threading
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
ASSIST = REPO / "bin" / "homelab-kitt-assist"
DOOR = REPO / "bin" / "homelab-kitt-door"

FAKE_CLAUDE = """#!/usr/bin/env bash
printf '%s\\n' "$@" > "$HOME/argv"
cat > "$HOME/stdin"
env > "$HOME/env"
echo '{"type":"result","is_error":false,"result":"ok"}'
"""


class Assist(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.home = Path(self.tmp.name)
        (self.home / ".local" / "bin").mkdir(parents=True)
        claude = self.home / ".local" / "bin" / "claude"
        claude.write_text(FAKE_CLAUDE)
        claude.chmod(0o755)

    def tearDown(self):
        self.tmp.cleanup()

    def run_assist(self, *args, stdin="Chris asked: voice logs?"):
        env = {"KITT_ASSIST_HOME": str(self.home), "PATH": "/usr/bin:/bin"}
        return subprocess.run([str(ASSIST), *args], input=stdin, capture_output=True, text=True, env=env, timeout=30)

    def argv(self):
        return (self.home / "argv").read_text().splitlines()

    def test_act_runs_claude_in_auto_mode_never_bypass(self):
        r = self.run_assist("900001", "act")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn('"result":"ok"', r.stdout)
        a = self.argv()
        self.assertEqual(a[a.index("--permission-mode") + 1], "auto")
        self.assertNotIn("bypassPermissions", a)
        self.assertNotIn("--dangerously-skip-permissions", a)
        self.assertNotIn("--tools", a)  # all of Claude Code's tools
        self.assertEqual(a[a.index("--model") + 1], "claude-haiku-5-5")
        self.assertIn("You are kitt's lookup run", a[a.index("--append-system-prompt") + 1])
        self.assertEqual((self.home / "stdin").read_text(), "Chris asked: voice logs?")
        self.assertIn("KITT_ASSIST=1", (self.home / "env").read_text().splitlines())

    def test_read_gives_only_reading_tools(self):
        r = self.run_assist("900002", "read")
        self.assertEqual(r.returncode, 0, r.stderr)
        a = self.argv()
        self.assertEqual(a[a.index("--permission-mode") + 1], "dontAsk")
        self.assertEqual(a[a.index("--tools") + 1], "Read,Grep,Glob,Bash")
        allowed = a[a.index("--allowedTools") + 1:a.index("--output-format")]
        self.assertNotIn("Bash", allowed)  # never Bash without a pattern
        self.assertNotIn("Edit", allowed)
        self.assertNotIn("Write", allowed)
        bash = [t for t in allowed if t.startswith("Bash(")]
        self.assertTrue(bash)
        for t in bash:
            self.assertNotRegex(t, r"gh pr merge|homelab-admin service|run_job|kitt-door task|systemctl restart|git push",
                                t)

    def test_bad_arguments_start_nothing(self):
        for args in (["x", "act"], ["1", "root"], ["1"], []):
            r = self.run_assist(*args)
            self.assertEqual(r.returncode, 2, args)
            self.assertFalse((self.home / "argv").exists(), args)


class FakeInbox(http.server.BaseHTTPRequestHandler):
    calls = []
    status = 200

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        FakeInbox.calls.append((self.path, self.headers.get("Authorization"), body))
        self.send_response(FakeInbox.status)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(json.dumps({"ok": FakeInbox.status == 200}).encode())

    def log_message(self, *a):
        pass


class Door(unittest.TestCase):
    def setUp(self):
        FakeInbox.calls, FakeInbox.status = [], 200
        self.server = http.server.HTTPServer(("127.0.0.1", 0), FakeInbox)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.tmp = tempfile.TemporaryDirectory()
        self.token = Path(self.tmp.name) / "token"
        self.token.write_text("secret-token\n")

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.tmp.cleanup()

    def door(self, *args):
        env = {**os.environ, "KITT_ASSIST_TOKEN": str(self.token),
               "INBOX_URL": f"http://127.0.0.1:{self.server.server_port}"}
        return subprocess.run(["python3", "-I", str(DOOR), *args], capture_output=True, text=True, env=env, timeout=30)

    def test_an_action_goes_to_the_chat_door_with_the_token(self):
        r = self.door("task", "repo=auto", "text=fix the voice check")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(FakeInbox.calls, [("/api/chat/action", "Bearer secret-token",
                                            {"action": "task", "repo": "auto", "text": "fix the voice check"})])

    def test_a_refusal_is_exit_1_with_the_reason(self):
        FakeInbox.status = 403
        r = self.door("approve", "brief=H-036")
        self.assertEqual(r.returncode, 1)
        self.assertIn("HTTP 403", r.stderr)

    def test_bad_fields_send_nothing(self):
        r = self.door("task", "no-equals-sign")
        self.assertEqual(r.returncode, 2)
        self.assertEqual(FakeInbox.calls, [])


if __name__ == "__main__":
    unittest.main()
