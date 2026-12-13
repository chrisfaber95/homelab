"""A kitt conversation summary (H-037) is picked up by second-brain-ingest like an /ingest note, and --all (started by
second-brain-inbox.path) processes every note in raw/inbox. The note is written the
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


FAKE_STAYS = """#!/usr/bin/env bash
# a vault session that edits a page but leaves the note where it is (as on 2026-12-11, when its git mv was refused)
echo "$@" >> "$HOME/claude-args"
echo "# page $RANDOM" >> wiki/kitt-conversation.md
echo "ingested"
"""
FAKE_FAILS = """#!/usr/bin/env bash
echo "usage limit reached" >&2
exit 1
"""


class IngestAll(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        tmp = self.tmp.name
        self.home, self.vault = Path(tmp, "home"), Path(tmp, "vault")
        self.home.mkdir()
        for d in ("raw/inbox", "raw/sources", "wiki"):
            self.vault.joinpath(d).mkdir(parents=True)
        self.vault.joinpath("wiki", ".keep").write_text("")
        self.vault.joinpath("raw", "sources", ".keep").write_text("")
        self.vault.joinpath("raw", "inbox", ".gitkeep").write_text("")
        git(self.vault, "init", "-q")
        git(self.vault, "add", "-A")
        git(self.vault, "commit", "-q", "-m", "start")

    def tearDown(self):
        self.tmp.cleanup()

    def run_ingest(self, fake_text, *args):
        fake = Path(self.tmp.name, "fake-claude")
        fake.write_text(fake_text)
        fake.chmod(0o755)
        env = {**os.environ, "GIT_AUTHOR_NAME": "t", "GIT_AUTHOR_EMAIL": "t@t", "GIT_COMMITTER_NAME": "t",
               "GIT_COMMITTER_EMAIL": "t@t", "HOME": str(self.home), "SECOND_BRAIN_DIR": str(self.vault),
               "CLAUDE_BIN": str(fake)}
        return subprocess.run([str(SCRIPT), *args], env=env, capture_output=True, text=True, timeout=60)

    def note(self, name):
        self.vault.joinpath("raw", "inbox", name).write_text(NOTE)  # untracked, as the backend leaves it

    def calls(self):
        f = self.home.joinpath("claude-args")
        return f.read_text().count("Follow .claude/skills/ingest") if f.exists() else 0

    def test_the_wrapper_moves_the_note_when_the_run_did_not(self):
        self.note("2026-12-10-kitt-conversation-1110.md")
        done = self.run_ingest(FAKE_STAYS, "raw/inbox/2026-12-10-kitt-conversation-1110.md")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertFalse(self.vault.joinpath("raw/inbox/2026-12-10-kitt-conversation-1110.md").exists())
        self.assertTrue(self.vault.joinpath("raw/sources/2026-12-10-kitt-conversation-1110.md").exists())
        args = self.home.joinpath("claude-args").read_text()
        self.assertIn("raw/sources/2026-12-10-kitt-conversation-1110.md", args)  # told where to cite it
        self.assertNotIn("git mv", args)  # the run no longer moves notes itself
        status = subprocess.run(["git", "status", "--porcelain"], cwd=self.vault, capture_output=True, text=True).stdout
        self.assertEqual(status, "")  # all committed

    def test_all_processes_every_note_and_only_moves_one_the_wiki_already_cites(self):
        self.note("2026-12-09-kitt-conversation-2048.md")
        self.note("2026-12-10-kitt-conversation-1519.md")
        self.note("2026-12-11-lap-journal-backlog-in-jira.md")
        self.vault.joinpath("wiki", "lap.md").write_text("[^1]: raw/sources/2026-12-11-lap-journal-backlog-in-jira.md\n")
        git(self.vault, "add", "wiki/lap.md")
        git(self.vault, "commit", "-q", "-m", "earlier ingest")
        done = self.run_ingest(FAKE_STAYS, "--all")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(self.calls(), 2)  # the already cited note costs no Claude run
        inbox = sorted(p.name for p in self.vault.joinpath("raw", "inbox").iterdir())
        self.assertEqual(inbox, [".gitkeep"])
        for n in ("2026-12-09-kitt-conversation-2048.md", "2026-12-10-kitt-conversation-1519.md",
                  "2026-12-11-lap-journal-backlog-in-jira.md"):
            self.assertTrue(self.vault.joinpath("raw", "sources", n).exists(), n)
        log = subprocess.run(["git", "log", "--format=%s"], cwd=self.vault, capture_output=True, text=True).stdout
        self.assertIn("ingest: 2026-12-11-lap-journal-backlog-in-jira (already in the wiki, moved to raw/sources)", log)

    def test_all_on_an_empty_inbox_runs_no_claude(self):
        done = self.run_ingest(FAKE_STAYS, "--all")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(self.calls(), 0)

    def test_a_failed_run_leaves_the_note_in_the_inbox_and_fails(self):
        self.note("2026-12-11-kitt-conversation-1750.md")
        done = self.run_ingest(FAKE_FAILS, "--all")
        self.assertNotEqual(done.returncode, 0)
        self.assertTrue(self.vault.joinpath("raw/inbox/2026-12-11-kitt-conversation-1750.md").exists())

    def test_a_note_another_run_already_processed_is_not_an_error(self):
        self.vault.joinpath("raw", "sources", "2026-12-12-kitt-conversation-0631.md").write_text(NOTE)
        done = self.run_ingest(FAKE_STAYS, "raw/inbox/2026-12-12-kitt-conversation-0631.md")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertIn("already processed", done.stdout)
        self.assertEqual(self.calls(), 0)


if __name__ == "__main__":
    unittest.main()
