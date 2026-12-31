"""`turns`: a whole voice turn, step by step, from the moment the button is released to the first sound."""
import json
import statistics
import time

from .services import first_sentence, tokens_per_second
from .web import http

STEPS = ["upload", "stt", "intent", "action", "answer", "sound", "total"]
ONLY_IN = {"action": "home", "answer": "status"}  # a step that only one kind of turn has


class VoiceTurn:
    """Plays kitt and the backend's VoiceTurns for one phrase."""

    def __init__(self, sink, voice, model, notes, claude, home_url):
        self._sink, self._voice, self._model = sink, voice, model
        self._notes, self._claude, self._home_url = notes, claude, home_url

    def measure(self, kind, phrase, clip):
        """{step: seconds}, and what was heard and decided under names that start with _."""
        t = {"action": 0.0, "answer": 0.0}
        start = time.perf_counter()  # the button is released
        timed(t, "upload", http, "POST", self._sink.url, clip, {"Content-Type": "audio/wav"})
        text = timed(t, "stt", self._voice.transcribe, clip).get("text", "")
        answer = timed(t, "intent", self._model.ask, text)
        verdict = verdict_of(answer)
        if verdict == "command":
            # Unauthenticated: the round trip only, never a light.
            timed(t, "action", http, "GET", self._home_url + "/api/", timeout=30)
            reply = phrase["expect"]["answer"]
        else:
            reply = timed(t, "answer", self._ask_claude, text)
        timed(t, "sound", self._voice.speak, first_sentence(reply))
        t["total"] = time.perf_counter() - start
        t.update(_intent_tokens=answer["eval_count"], _intent_tok_s=tokens_per_second(answer), _heard=text,
                 _verdict=verdict, _ok=(verdict == "command") == (kind == "home") and bool(text))
        return t

    def _ask_claude(self, text):
        return self._claude.ask(f"Chris asked: {text}\n\nBox notes:\n{self._notes.about(text)}")


class TurnBench:
    def __init__(self, sources, voice, model, turn):
        self._sources, self._voice, self._model, self._turn = sources, voice, model, turn

    def run(self, kinds, runs):
        """{kind: {"median_s", "runs", "misrouted_or_unheard"}}."""
        self._model.ask("warm up")  # the model is loaded and in memory, as after any turn
        return {kind: score(kind, self._runs_of(kind, runs)) for kind in kinds}

    def _runs_of(self, kind, runs):
        pool = self._sources.phrases(kind)
        if not pool:
            raise SystemExit(f"no test phrases for {kind}")
        clips = {p["id"]: self._voice.speak(p["say"]) for p in pool}  # in memory only
        self._voice.transcribe(clips[pool[0]["id"]])  # first use of the recogniser after idle is not what is measured
        measured = []
        for i in range(runs):
            p = pool[i % len(pool)]
            t = self._turn.measure(kind, p, clips[p["id"]])
            print(f"{kind} {i + 1}/{runs}: {t['total']:.2f}s  heard {t['_heard']!r} -> {t['_verdict']}, "
                  f"intent {t['_intent_tokens']} tokens at {t['_intent_tok_s']:.1f}/s", flush=True)
            measured.append(t)
        return measured


def timed(times, step, call, *args, **options):
    start = time.perf_counter()
    result = call(*args, **options)
    times[step] = time.perf_counter() - start
    return result


def verdict_of(answer):
    try:
        return json.loads(answer["message"]["content"]).get("result")
    except ValueError:
        return None


def score(kind, runs):
    steps = [step for step in STEPS if ONLY_IN.get(step, kind) == kind]
    return {"median_s": {step: statistics.median(run[step] for run in runs) for step in steps}, "runs": runs,
            "misrouted_or_unheard": sum(not run["_ok"] for run in runs)}
