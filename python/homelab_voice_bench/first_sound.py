"""`tts`: the delay to the first sound of each voice, cold and warm."""
import statistics


class FirstSoundBench:
    def __init__(self, start_service, sentences):
        """`start_service()` gives a fresh PrivateVoice."""
        self._start_service, self._sentences = start_service, sentences

    def run(self, voices, runs):
        """{voice: {"cold": {sentence: times}, "warm": the same, "rss_mb"}}."""
        result = {}
        for voice in voices:
            result[voice] = {"cold": self._measure(voice, "cold", runs, self._cold)}
            service = self._start_service()
            service.first_sound(voice, "Warm up.")  # loads the model
            result[voice]["warm"] = self._measure(voice, "warm", runs, service.first_sound)
            result[voice]["rss_mb"] = round(service.rss_mb())
            service.stop()
        return result

    def _cold(self, voice, text):
        """The first request to a service that just started: the model loads in it."""
        service = self._start_service()
        seconds = service.first_sound(voice, text)
        service.stop()
        return seconds

    def _measure(self, voice, condition, runs, first_sound):
        found = {}
        for name, text in self._sentences.items():
            times = []
            for i in range(runs):
                times.append(first_sound(voice, text))
                print(f"{voice} {condition} {name} {i + 1}/{runs}: {times[-1]:.2f}s", flush=True)
            found[name] = {"runs": runs, "median_s": statistics.median(times), "min_s": min(times),
                           "max_s": max(times), "all_s": times}
        return found


def warm_gap(result, base, other):
    """{sentence: how many seconds `other` is slower than `base`}."""
    return {name: result[other]["warm"][name]["median_s"] - times["median_s"]
            for name, times in result[base]["warm"].items()}
