"""H-036: the switch "Kitt acts on its own" stays off while the feature is built: no install, build or deploy step may
turn it on (Chris, 2026-12-08). Only the homelab page's route (POST /discord/kitt_acts/on) may. This scans what a
rebuild or a deploy runs for any mention of the switch's name or its stored key.
Run: python3 -m unittest discover -s tests"""
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RUN_BY_DEPLOY = ["scripts", "changes", "config", "bin", "systemd", "deploy", "runner", "llm"]
NAMES = ("kitt_acts", "own:enabled")


class SwitchStaysOff(unittest.TestCase):
    def test_nothing_that_installs_or_deploys_mentions_the_switch(self):
        hits = []
        for d in RUN_BY_DEPLOY:
            for f in (ROOT / d).rglob("*"):
                if f.is_file() and "__pycache__" not in f.parts and f.suffix != ".pyc":
                    text = f.read_text(errors="ignore")
                    hits += [f"{f.relative_to(ROOT)}: {n}" for n in NAMES if n in text]
        self.assertEqual(hits, [])


if __name__ == "__main__":
    unittest.main()
