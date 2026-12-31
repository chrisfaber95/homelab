"""The ruleset for main (HL-2) requires exactly the jobs that CI has. Run: python3 -m unittest discover -s tests"""
import json
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


class Ruleset(unittest.TestCase):
    def test_required_checks_are_the_ci_jobs(self):
        """A required check that no job reports would block every merge for good."""
        rules = {rule["type"]: rule.get("parameters") for rule in
                 json.loads((ROOT / "config" / "github-ruleset-main.json").read_text())["rules"]}
        required = {check["context"] for check in rules["required_status_checks"]["required_status_checks"]}
        jobs = (ROOT / ".github" / "workflows" / "ci.yml").read_text().split("\njobs:\n")[1]
        self.assertEqual(required, set(re.findall(r"^  ([\w-]+):$", jobs, re.M)))


if __name__ == "__main__":
    unittest.main()
