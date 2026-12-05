"""bin/homelab-voice-bench (H-033): the prompts it times are the ones the backend uses, and the test phrases it speaks
are the recorded set. No service is called. Run: python3 -m unittest tests.test_voice_bench"""
import importlib.machinery
import importlib.util
import json
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
loader = importlib.machinery.SourceFileLoader("voice_bench", str(ROOT / "bin/homelab-voice-bench"))
spec = importlib.util.spec_from_loader("voice_bench", loader)
bench = importlib.util.module_from_spec(spec)
loader.exec_module(bench)


class VoiceBenchTest(unittest.TestCase):
    def test_intent_prompt_is_the_backends(self):
        system = bench.java_text_block(bench.HOME_INTENT, "SYSTEM")
        self.assertTrue(system.startswith("You turn one chat message into a home command"))
        self.assertIn('"bureaulamp uit" -> {"result":"command"', system)  # nested quotes and examples kept
        self.assertTrue(system.endswith("{\"result\":\"none\"}\n"))
        self.assertFalse(system.startswith(" "))  # the indentation of the source is stripped

    def test_claude_prompt_is_the_backends(self):
        system = bench.java_text_block(bench.ANSWERER, "SYSTEM")
        self.assertTrue(system.startswith("You are kitt, the voice of Chris's homelab box."))
        self.assertIn("APPROVE H-033", system)

    def test_phrases(self):
        home = bench.phrases("home")
        self.assertGreaterEqual(len(home), 3)
        self.assertTrue(all(p["model"]["result"] == "command" and p["expect"]["answer"] for p in home))
        status = bench.phrases("status")
        self.assertGreaterEqual(len(status), 3)
        self.assertTrue(all(not p.get("model") or p["model"]["result"] == "none" for p in status))

    def test_items_are_the_ones_the_phrases_use(self):
        used = {p["model"]["item"] for p in bench.phrases("home")}
        for item in used:
            self.assertIn(item, bench.ITEMS)

    def test_first_sentence(self):
        self.assertEqual(bench.first_sentence("The box is fine. Nothing runs."), "The box is fine.")
        self.assertEqual(bench.first_sentence("No full stop"), "No full stop")


if __name__ == "__main__":
    unittest.main()
