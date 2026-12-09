"""A kitt conversation summary (H-037) is picked up by second-brain-ingest like an /ingest note. The note is written the
way the backend writes it (ConversationSummaries: raw/inbox/<date>-kitt-conversation-<HHmm>.md) into a test vault; a
stand-in for the claude CLI plays the vault session and moves it out of raw/inbox, as the vault's ingest does.
Run: python3 -m unittest tests.test_summary_ingest"""
import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent.parent / "claude" / "bin" / "second-brain-ingest"
NOTE = """# Kitt conversation, 2026-12-09

Source: kitt, the conversation of 2026-12-09 (2026-12-09T10:00:00+00:00 to 2026-12-09T10:45:00+00:00).

## Decisions

- Kitt keeps Piper for Dutch.

## Small talk

Kept to train kitt's tone and as a note for Chris.

Chris said good morning.
"""
FAKE_CLAUDE = """#!/usr/bin/env bash
# the vault session: remember the prompt, move the note out of raw/inbox, add a page
echo "$@" > "$HOME/claude-args"
note=$(grep -o 'raw/inbox/[A-Za-z0-9._-]*\\.md' <<<"$*" | head -1)
git mv "$note" raw/sources/
echo "# page" > wiki/kitt-conversation.md
echo "ingested $note"
"""


def git(cwd, *args):
    subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@t", *args], cwd=cwd, check=True, capture_output=True)


class SummaryIngest(unittest.TestCase):
    def test_a_summary_note_is_ingested_like_an_ingest_note(self):
        with tempfile.TemporaryDirectory() as tmp:
            home, vault = Path(tmp, "home"), Path(tmp, "vault")
            home.mkdir()
            for d in ("raw/inbox", "raw/sources", "wiki"):
                vault.joinpath(d).mkdir(parents=True)
            vault.joinpath("wiki", ".keep").write_text("")
            vault.joinpath("raw", "sources", ".keep").write_text("")
            name = "2026-12-09-kitt-conversation-1000.md"
            self.assertRegex(f"raw/inbox/{name}", r"^raw/inbox/[A-Za-z0-9._-]+\.md$")  # the script's own rule for a note name
            vault.joinpath("raw", "inbox", name).write_text(NOTE)
            git(vault, "init", "-q")
            git(vault, "add", "-A")
            git(vault, "commit", "-q", "-m", "start")
            fake = Path(tmp, "fake-claude")
            fake.write_text(FAKE_CLAUDE)
            fake.chmod(0o755)
            env = {**os.environ, "GIT_AUTHOR_NAME": "t", "GIT_AUTHOR_EMAIL": "t@t", "GIT_COMMITTER_NAME": "t", "GIT_COMMITTER_EMAIL": "t@t", "HOME": str(home), "SECOND_BRAIN_DIR": str(vault), "CLAUDE_BIN": str(fake)}
            done = subprocess.run([str(SCRIPT), f"raw/inbox/{name}"], env=env, capture_output=True, text=True, timeout=60)
            self.assertEqual(done.returncode, 0, done.stderr)
            self.assertFalse(vault.joinpath("raw", "inbox", name).exists())  # processed: out of the inbox
            self.assertTrue(vault.joinpath("raw", "sources", name).exists())
            self.assertIn(f"raw/inbox/{name}", home.joinpath("claude-args").read_text())
            log = subprocess.run(["git", "log", "-1", "--format=%s"], cwd=vault, capture_output=True, text=True).stdout
            self.assertTrue(re.match(r"ingest: 2026-12-09-kitt-conversation-1000", log), log)


if __name__ == "__main__":
    unittest.main()
