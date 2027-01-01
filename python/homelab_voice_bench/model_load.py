"""`llm`: the local model alone, once while voice is idle and once while voice work goes on behind it."""
import statistics
import threading
import time

from .services import tokens_per_second


class VoiceLoad:
    """Speech-to-text and speech in the background, `pause` seconds apart. Use as a context manager."""

    def __init__(self, voice, clip, pause):
        self._voice, self._clip, self._pause = voice, clip, pause
        self._stop, self._thread = threading.Event(), threading.Thread(target=self._work, daemon=True)
        self.rounds = 0

    def __enter__(self):
        self._thread.start()
        time.sleep(3)  # let the voice work get going before the first request
        return self

    def __exit__(self, *_):
        self._stop.set()
        self._thread.join()

    def _work(self):
        while not self._stop.is_set():
            self._voice.transcribe(self._clip)
            self._voice.speak("The desk lamp is now red.")
            self.rounds += 1
            self._stop.wait(self._pause)


class ModelBench:
    def __init__(self, sources, voice, model):
        self._phrases, self._voice, self._model = sources.phrases("home"), voice, model

    def run(self, runs, pause):
        clip = self._voice.speak(self._phrases[0]["say"])
        self._model.ask("warm up")
        self._voice.transcribe(clip)
        idle = self._phase("voice idle", runs)
        with VoiceLoad(self._voice, clip, pause) as load:
            busy = self._phase("voice busy", runs)
        return {"idle": idle, "busy": {**busy, "voice_rounds": load.rounds},
                "speed_drop_pct": (idle["tok_s"] - busy["tok_s"]) / idle["tok_s"] * 100,
                "wall_rise_pct": (busy["wall_s"] - idle["wall_s"]) / idle["wall_s"] * 100}

    def _phase(self, label, runs):
        rates, walls = [], []
        for i in range(runs):
            start = time.perf_counter()
            answer = self._model.ask(self._phrases[i % len(self._phrases)]["say"])
            walls.append(time.perf_counter() - start)
            rates.append(tokens_per_second(answer))
            print(f"{label} {i + 1}/{runs}: {walls[-1]:.2f}s, {rates[-1]:.1f} tok/s", flush=True)
        return {"tok_s": statistics.median(rates), "wall_s": statistics.median(walls)}
