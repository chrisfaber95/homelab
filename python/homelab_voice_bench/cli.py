"""The command line of homelab-voice-bench. The addresses and the model can be replaced by environment variables."""
import argparse
import json
from functools import partial
from pathlib import Path

from .backend_sources import BackendSources
from .first_sound import FirstSoundBench, warm_gap
from .model_load import ModelBench
from .private_voice import PrivateVoice
from .report import first_sound_report, gap_report, model_report, turns_report
from .services import BoxNotes, ClaudeRun, LocalModel, VoiceService
from .sink import Sink
from .turns import TurnBench, VoiceTurn


def main(repo, env, description):
    options = parser(repo, description).parse_args()
    bench = Bench(repo, env)
    result = {}
    if options.mode in ("turns", "all"):
        result["turns"] = bench.turns(options)
    if options.mode in ("llm", "all"):
        result["llm"] = bench.llm(options)
    if options.mode == "tts":
        result["tts"] = bench.tts(options)
    if options.json:
        Path(options.json).write_text(json.dumps(result, indent=1))


def parser(repo, description):
    top = argparse.ArgumentParser(description=description)
    top.add_argument("mode", choices=["turns", "llm", "all", "tts"])
    top.add_argument("--voices", default="en_GB-alan-medium,kokoro-bm_george", help="tts: the baseline first, then the voice to compare")
    top.add_argument("--python", default="/var/lib/homelab-voice/venv/bin/python", help="tts: python of a venv with the voice engines")
    top.add_argument("--data", default="/var/lib/homelab-voice", help="tts: VOICE_DATA of the private service (models and voices)")
    top.add_argument("--config", default=str(repo / "config/voice.json"), help="tts: voice config")
    top.add_argument("--runs", type=int, default=10)
    top.add_argument("--kinds", default="home,status", help="turns: home, status or both")
    top.add_argument("--voice-pause", type=float, default=0.0,
                     help="llm: seconds of rest between the voice rounds of the busy phase (0 = nonstop, the worst case)")
    top.add_argument("--json", help="also write the raw numbers (timings only, no audio) to this file")
    return top


class Bench:
    """Puts the parts together, one method per mode."""

    def __init__(self, repo, env):
        self._repo, self._env = repo, env
        self._sources = BackendSources(repo)
        self._voice = VoiceService(env.get("VOICE_URL", "http://127.0.0.1:8132"), env.get("VOICE_VOICE", ""))
        self._model = LocalModel(env.get("OLLAMA_URL", "http://127.0.0.1:11434"),
                                 env.get("HOME_INTENT_MODEL", "llama3.1:8b"), int(env.get("HOME_INTENT_NUM_CTX", "2048")),
                                 self._sources.intent_prompt())

    def turns(self, options):
        for service, name in ((self._voice, "the voice service"), (self._model, "Ollama")):
            if not service.is_up():
                raise SystemExit(f"{name} is not answering at {service.url}")
        notes = BoxNotes(self._repo / "bin/homelab-health", self._env.get("SEARCH_URL", "http://127.0.0.1:8019"))
        claude = ClaudeRun(self._repo / "bin/homelab-inbox-task", self._sources.claude_prompt())
        turn = VoiceTurn(Sink(), self._voice, self._model, notes, claude,
                         self._env.get("HOME_URL", "http://100.85.70.34:8110"))
        result = TurnBench(self._sources, self._voice, self._model, turn).run(options.kinds.split(","), options.runs)
        print(turns_report(result, options.runs, self._model.name))
        return result

    def llm(self, options):
        result = ModelBench(self._sources, self._voice, self._model).run(options.runs, options.voice_pause)
        print(model_report(result, options.runs, self._model.name, options.voice_pause))
        return result

    def tts(self, options):
        sentences = json.loads((self._repo / "voice/latency-sentences.json").read_text())
        start = partial(PrivateVoice, options.python, self._repo / "voice/voice_server.py", options.data, options.config)
        voices = options.voices.split(",")
        result = FirstSoundBench(start, {name: text for name, text in sentences.items() if not name.startswith("_")}) \
            .run(voices, options.runs)
        print(first_sound_report(result))
        if len(voices) == 2:
            result["warm_gap_s"] = warm_gap(result, *voices)
            print(gap_report(result["warm_gap_s"], *voices))
        return result
