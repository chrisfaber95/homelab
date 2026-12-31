"""The shared cases for "CI is green" (HL-8), as Python judges them; CiRulesTest.java runs the same ones.
Run: python3 -m unittest discover -s tests"""
import json
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "python"))
from homelab_shared.ci_rules import judge  # noqa: E402


class SharedCases(unittest.TestCase):
    def test_every_case(self):
        for case in json.loads((ROOT / "tests" / "ci_cases.json").read_text())["cases"]:
            with self.subTest(case["name"]):
                runs = [{"status": status, "conclusion": conclusion} for status, conclusion in case["runs"]]
                state, run = judge(runs, case["workflows"], case["minutes"] * 60)
                self.assertEqual(state, case["expect"])
                self.assertIs(run, runs[case["run"]] if "run" in case else None)


if __name__ == "__main__":
    unittest.main()
