"""bin/homelab-voice-bench (H-033): the prompts it times are the ones the backend uses, and the test phrases it speaks
are the recorded set. No service is called. Run: python3 -m unittest tests.test_voice_bench"""
import sys
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "python"))

from homelab_voice_bench.backend_sources import ITEMS, BackendSources, java_text_block  # noqa: E402
from homelab_voice_bench.report import turns_report  # noqa: E402
from homelab_voice_bench.services import first_sentence  # noqa: E402
from homelab_voice_bench.turns import STEPS, VoiceTurn, score  # noqa: E402

sources = BackendSources(ROOT)
bench = SimpleNamespace(java_text_block=java_text_block, HOME_INTENT=sources.home_intent, ANSWERER=sources.answerer,
                        phrases=sources.phrases, ITEMS=ITEMS, first_sentence=first_sentence)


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


class FakeServices:
    """The voice service, the local model, the box notes and Claude in one."""
    url = "http://127.0.0.1:1/"

    def __init__(self, result):
        self.result, self.spoken = result, []

    def transcribe(self, clip):
        return {"text": "is all well?"}

    def speak(self, text):
        self.spoken.append(text)

    def about(self, question):
        return "all checks OK"

    def ask(self, message):
        if "Box notes" in message:
            return "All is well. Nothing runs."
        return {"message": {"content": f'{{"result":"{self.result}"}}'}, "eval_count": 20, "eval_duration": 2e9}


class Turns(unittest.TestCase):
    def measure(self, result, kind):
        fake = FakeServices(result)
        with mock.patch("homelab_voice_bench.turns.http"):
            turn = VoiceTurn(fake, fake, fake, fake, fake, "http://home").measure(
                kind, {"expect": {"answer": "The lamp is on. Good."}}, b"clip")
        return turn, fake.spoken

    def test_a_status_turn_goes_to_claude_and_a_home_turn_does_not(self):
        turn, spoken = self.measure("none", "status")
        self.assertEqual((spoken, turn["action"], turn["_ok"], turn["_intent_tok_s"]), (["All is well."], 0.0, True, 10))
        self.assertGreater(turn["answer"], 0)
        turn, spoken = self.measure("command", "home")
        self.assertEqual((spoken, turn["answer"], turn["_ok"]), (["The lamp is on."], 0.0, True))
        self.assertGreater(turn["action"], 0)

    def test_the_report_has_the_medians_and_counts_wrong_routes(self):
        runs = [{**dict.fromkeys(STEPS, 1.0), "total": total, "_ok": total < 9} for total in (3, 5, 9)]
        report = turns_report({"home": score("home", runs)}, 3, "model")
        self.assertIn("(1 of 3 not heard or routed as expected)", report)
        self.assertIn("| step | upload | stt | intent | action | sound | total |", report)
        self.assertIn("first sound 5.00 s: OVER the 4 s target", report)


if __name__ == "__main__":
    unittest.main()
