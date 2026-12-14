"""Kitt's idea run (docs/kitt.md): bin/homelab-kitt-idea gives Claude the web and nothing else. A fake `claude` on PATH
records its arguments and environment. Nothing real is called.

Run: python3 -m unittest tests.test_kitt_idea
"""
import subprocess
import tempfile
import unittest
from pathlib import Path

IDEA = Path(__file__).resolve().parent.parent / "bin" / "homelab-kitt-idea"

FAKE_CLAUDE = """#!/usr/bin/env bash
printf '%s\\n' "$@" > "$HOME/argv"
cat > "$HOME/stdin"
env > "$HOME/env"
echo '{"type":"result","is_error":false,"result":"ok"}'
"""


class Idea(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.home = Path(self.tmp.name)
        (self.home / ".local" / "bin").mkdir(parents=True)
        claude = self.home / ".local" / "bin" / "claude"
        claude.write_text(FAKE_CLAUDE)
        claude.chmod(0o755)

    def tearDown(self):
        self.tmp.cleanup()

    def run_idea(self, *args):
        env = {"KITT_IDEA_HOME": str(self.home), "PATH": "/usr/bin:/bin", "KITT_ASSIST": "1"}
        return subprocess.run([str(IDEA), *args], input="the prompt", capture_output=True, text=True, env=env, timeout=30)

    def test_web_tools_only_and_no_assist_exception(self):
        r = self.run_idea("5", "claude-opus-5-5")
        self.assertEqual(r.returncode, 0, r.stderr)
        a = (self.home / "argv").read_text().splitlines()
        self.assertEqual(a[a.index("--model") + 1], "claude-opus-5-5")
        self.assertEqual(a[a.index("--tools") + 1], "WebSearch,WebFetch")
        allowed = a[a.index("--allowedTools") + 1:a.index("--disallowedTools")]
        self.assertEqual(allowed, ["WebSearch", "WebFetch"])
        self.assertIn("Bash", a)  # only in the denied list
        self.assertIn("--strict-mcp-config", a)
        self.assertNotIn("--mcp-config", a)
        self.assertNotIn("bypassPermissions", a)
        self.assertEqual((self.home / "stdin").read_text(), "the prompt")
        env = (self.home / "env").read_text().splitlines()
        self.assertNotIn("KITT_ASSIST=1", env)
        self.assertIn("CLAUDE_CODE_DISABLE_CLAUDE_MDS=1", env)

    def test_bad_arguments_are_refused(self):
        self.assertEqual(self.run_idea("x", "claude-opus-5-5").returncode, 2)
        self.assertEqual(self.run_idea("5", "rm -rf").returncode, 2)


if __name__ == "__main__":
    unittest.main()
