"""Speech engine of the voice service (H-033): audio decoding, the "was there speech" check, speech-to-text with a
Whisper-family model (faster-whisper, CPU) and text-to-speech with Piper or, for the English voices that say so, Kokoro-82M
(H-037). docs/voice.md.

Audio is only ever held in memory: an upload is decoded from bytes, never written to a file, so there is nothing to
delete afterwards (the unit also has no writable path). The heavy engines are imported lazily, so the rest of the module
(and the tests, with fake backends) needs nothing but the standard library."""
import base64
import io
import re
import threading
import time
import wave
from array import array

RATE = 16000  # what Whisper wants: 16 kHz, mono

REASONS = {
    "too_short": "That was too short to understand. Hold the button and speak a little longer.",
    "silence": "I did not hear anything.",
    "noise": "I heard noise but no speech I could understand.",
    "unreadable": "I could not read that audio.",
}


class Undecodable(Exception):
    """The upload is not audio we can read."""


# ---------------------------------------------------------------- decoding and the speech check

def _resample(samples, src_rate):
    """Linear resample of int16 mono samples to RATE (good enough for speech recognition)."""
    if src_rate == RATE or not samples:
        return samples
    n_out = int(len(samples) * RATE / src_rate)
    out = array("h", bytes(2 * n_out))
    ratio = src_rate / RATE
    last = len(samples) - 1
    for i in range(n_out):
        pos = i * ratio
        j = int(pos)
        frac = pos - j
        a = samples[j]
        b = samples[min(j + 1, last)]
        out[i] = int(a + (b - a) * frac)
    return out


def _decode_wav(data):
    try:
        with wave.open(io.BytesIO(data), "rb") as w:
            channels, width, rate = w.getnchannels(), w.getsampwidth(), w.getframerate()
            frames = w.readframes(w.getnframes())
    except (wave.Error, EOFError) as exc:
        raise Undecodable(f"not a readable WAV: {exc}") from exc
    if width != 2 or channels < 1:
        raise Undecodable("only 16-bit PCM WAV is read directly")
    samples = array("h")
    samples.frombytes(frames[: len(frames) - len(frames) % (2 * channels)])
    if channels > 1:
        samples = array("h", (sum(samples[i:i + channels]) // channels for i in range(0, len(samples), channels)))
    return _resample(samples, rate)


def _decode_container(data):
    """webm/opus, ogg, mp4, mp3 ...: PyAV (installed with faster-whisper) reads it straight from memory."""
    try:
        from faster_whisper import decode_audio
        import numpy as np
        audio = decode_audio(io.BytesIO(data), sampling_rate=RATE)
    except ImportError as exc:
        raise Undecodable("no decoder for this format is installed") from exc
    except Exception as exc:  # PyAV raises many error types for bad input
        raise Undecodable(f"cannot decode the audio: {exc}") from exc
    pcm = (np.clip(audio, -1.0, 1.0) * 32767).astype("<i2")
    out = array("h")
    out.frombytes(pcm.tobytes())
    return out


def decode(data):
    """Bytes of an uploaded clip -> 16 kHz mono int16 samples (array('h'))."""
    if not data:
        raise Undecodable("empty upload")
    if data[:4] == b"RIFF" and data[8:12] == b"WAVE":
        return _decode_wav(data)
    return _decode_container(data)


def frame_levels(samples, frame_ms=30):
    """RMS of every frame, as a fraction of full scale."""
    size = RATE * frame_ms // 1000
    levels = []
    for start in range(0, len(samples) - size + 1, size):
        frame = samples[start:start + size]
        levels.append((sum(s * s for s in frame) / size) ** 0.5 / 32768)
    return levels


def assess(samples, cfg):
    """None when the clip is worth sending to the recogniser, else the reason it can't be understood."""
    if len(samples) < cfg["min_seconds"] * RATE:
        return "too_short"
    voiced = sum(1 for level in frame_levels(samples) if level >= cfg["silence_rms"])
    if voiced * 0.030 < cfg["min_voiced_seconds"]:
        return "silence"
    return None


# ---------------------------------------------------------------- speech-to-text

class WhisperBackend:
    """faster-whisper on the CPU. The model is multilingual (never an `.en` model), so Dutch is a language parameter."""

    def __init__(self, cfg, data_dir):
        self.cfg, self.data_dir, self._model = cfg, data_dir, None

    def _load(self):
        if self._model is None:
            from faster_whisper import WhisperModel
            self._model = WhisperModel(f"{self.data_dir}/models/{self.cfg['model']}", device=self.cfg["device"],
                                       compute_type=self.cfg["compute_type"], cpu_threads=self.cfg["cpu_threads"])
        return self._model

    def run(self, samples, language):
        """-> (text, language, segments): segments that are mostly noise are left out."""
        import numpy as np
        audio = np.frombuffer(samples.tobytes(), dtype="<i2").astype("float32") / 32768.0
        segments, info = self._load().transcribe(
            audio, language=language, beam_size=1, condition_on_previous_text=False, vad_filter=True,
            vad_parameters={"min_silence_duration_ms": 300})
        kept = [s for s in segments if not (s.no_speech_prob > 0.6 and s.avg_logprob < -1.0)]
        return " ".join(s.text.strip() for s in kept).strip(), info.language, kept


class Transcriber:
    """One upload in, one verdict out. Only one recognition runs at a time (the model is not thread safe)."""

    def __init__(self, backend, cfg):
        self.backend, self.cfg, self.lock = backend, cfg, threading.Lock()

    def check_language(self, language):
        if language in (None, "", "auto"):
            return None
        if not re.fullmatch(r"[a-z]{2,3}", language):
            raise ValueError(f"unknown language '{language}'")
        return language

    def transcribe(self, data, language=None):
        started = time.monotonic()
        language = self.check_language(language or self.cfg["default_language"])
        try:
            try:
                samples = decode(data)
            except Undecodable:
                return self._no("unreadable", 0.0, started)
            seconds = len(samples) / RATE
            reason = assess(samples, self.cfg)
            if reason:
                return self._no(reason, seconds, started)
            with self.lock:
                text, detected, _ = self.backend.run(samples, language)
            if len(re.sub(r"[\W_]+", "", text)) < 2:
                return self._no("noise", seconds, started)
            return {"understood": True, "text": text, "language": detected or language, "duration_s": round(seconds, 2),
                    "ms": round((time.monotonic() - started) * 1000)}
        finally:
            # The clip lived in memory only. Drop the references right away so it does not linger in this process.
            data = samples = None  # noqa: F841

    @staticmethod
    def _no(reason, seconds, started):
        return {"understood": False, "reason": reason, "message": REASONS[reason], "text": "",
                "duration_s": round(seconds, 2), "ms": round((time.monotonic() - started) * 1000)}


# ---------------------------------------------------------------- text-to-speech

_ABBREVIATIONS = {"mr", "mrs", "ms", "dr", "prof", "st", "vs", "etc", "e.g", "i.e", "approx"}
_SPLIT = re.compile(r"(?<=[.!?…])[\"')\]]*\s+|\n+")


def clean_for_speech(text):
    """Drop markdown marks that would be read out loud."""
    text = re.sub(r"```.*?```", " ", text, flags=re.S)
    text = re.sub(r"[`*_#>]+", "", text)
    text = re.sub(r"\[([^\]]+)\]\([^)]*\)", r"\1", text)
    return text.strip()


def split_sentences(text, max_chars=300):
    """Split text into sentences, so a caller can start playing the first one early. Over-long sentences are cut at
    commas or semicolons (and as a last resort at a space) to keep the time to the first sound short."""
    out, pending = [], ""
    for piece in _SPLIT.split(clean_for_speech(text)):
        piece = piece.strip()
        if not piece:
            continue
        pending = f"{pending} {piece}".strip() if pending else piece
        if pending.rstrip(".").split(" ")[-1].lower() in _ABBREVIATIONS and not pending.endswith(("!", "?")):
            continue  # "Dr. Who": that full stop is not the end of a sentence
        out.append(pending)
        pending = ""
    if pending:
        out.append(pending)
    result = []
    for sentence in out:
        while len(sentence) > max_chars:
            cut = max(sentence.rfind(m, 0, max_chars) for m in (", ", "; ", ": "))
            cut = cut + 1 if cut > 0 else sentence.rfind(" ", 0, max_chars)
            cut = cut if cut > 0 else max_chars
            result.append(sentence[:cut].strip())
            sentence = sentence[cut:].strip()
        if sentence:
            result.append(sentence)
    return [s for s in result if re.search(r"\w", s)]


def wav_bytes(pcm16, rate):
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(pcm16)
    return buf.getvalue()


class PiperBackend:
    """Piper through its Python package. Voices load on first use and stay loaded."""

    def __init__(self, data_dir):
        self.data_dir, self._voices = data_dir, {}

    def synthesize(self, voice_cfg, text):
        """-> (sample_rate, int16 bytes) of one piece of text."""
        voice = self._voices.get(voice_cfg["id"])
        if voice is None:
            try:
                from piper_tts import PiperVoice
            except ImportError:
                from piper import PiperVoice
            voice = self._voices[voice_cfg["id"]] = PiperVoice.load(f"{self.data_dir}/voices/{voice_cfg['id']}.onnx")
        chunks = list(voice.synthesize(text))
        if not chunks:
            return voice.config.sample_rate, b""
        return chunks[0].sample_rate, b"".join(c.audio_int16_bytes for c in chunks)


class KokoroBackend:
    """Kokoro-82M through kokoro-onnx (onnxruntime on the CPU, no torch). The model loads on first use and stays loaded.
    Its threads are capped (`threads` in config/voice.json) so it cannot starve the box's other services."""

    def __init__(self, data_dir, cfg):
        self.data_dir, self.cfg, self._kokoro = data_dir, cfg, None

    def _load(self):
        if self._kokoro is None:
            import onnxruntime
            from kokoro_onnx import Kokoro
            opts = onnxruntime.SessionOptions()
            opts.intra_op_num_threads = self.cfg.get("threads", 2)
            opts.inter_op_num_threads = 1
            folder = f"{self.data_dir}/kokoro"
            session = onnxruntime.InferenceSession(f"{folder}/{self.cfg['model_file']}", sess_options=opts,
                                                   providers=["CPUExecutionProvider"])
            self._kokoro = Kokoro.from_session(session, f"{folder}/{self.cfg['voices_file']}")
        return self._kokoro

    def synthesize(self, voice_cfg, text):
        """-> (sample_rate, int16 bytes) of one piece of text."""
        import numpy as np
        lang = "en-gb" if voice_cfg["language"] == "en_GB" else "en-us"
        audio, rate = self._load().create(text, voice=voice_cfg["kokoro_voice"], speed=1.0, lang=lang)
        return rate, (np.clip(audio, -1.0, 1.0) * 32767).astype("<i2").tobytes()


class EngineSwitch:
    """Sends a voice to its engine: voices with `"engine": "kokoro"` go to Kokoro, all others (Dutch, and any language
    Kokoro lacks) to Piper."""

    def __init__(self, piper, kokoro):
        self.engines = {"piper": piper, "kokoro": kokoro}

    def synthesize(self, voice_cfg, text):
        return self.engines[voice_cfg.get("engine", "piper")].synthesize(voice_cfg, text)


class Speaker:
    """Text to WAV with a chosen voice, whole or sentence by sentence. One synthesis at a time."""

    def __init__(self, backend, voices, default_voice, sample_text, sample_text_nl=None):
        self.backend, self.voices, self.default_voice = backend, {v["id"]: v for v in voices}, default_voice
        self.sample_text, self.lock, self._samples = sample_text, threading.Lock(), {}
        self.sample_text_nl = sample_text_nl or sample_text

    def voice(self, voice_id):
        voice = self.voices.get(voice_id or self.default_voice)
        if voice is None:
            raise KeyError(voice_id)
        return voice

    def speak(self, text, voice_id=None):
        """One WAV for one piece of text (a caller streaming an answer sends one sentence at a time)."""
        voice = self.voice(voice_id)
        with self.lock:
            rate, pcm = self.backend.synthesize(voice, text)
        return wav_bytes(pcm, rate)

    def speak_sentences(self, text, voice_id=None):
        """Yield (index, sentence, WAV) one sentence at a time: the first is ready long before the last."""
        voice = self.voice(voice_id)
        for index, sentence in enumerate(split_sentences(text)):
            with self.lock:
                rate, pcm = self.backend.synthesize(voice, sentence)
            yield index, sentence, wav_bytes(pcm, rate)

    def listing(self):
        return [{"id": v["id"], "name": v["name"], "language": v["language"], "description": v["description"],
                 "sample_url": f"/v1/voices/{v['id']}/sample"} for v in self.voices.values()]

    def sample_line(self, voice):
        """The fixed sample line in the voice's language (Dutch voices read a Dutch line)."""
        return self.sample_text_nl if voice["language"].startswith("nl") else self.sample_text

    def sample(self, voice_id):
        """A short clip of the voice saying a fixed text. Kept in memory after the first time: no file."""
        voice = self.voice(voice_id)
        if voice["id"] not in self._samples:
            self._samples[voice["id"]] = self.speak(self.sample_line(voice).format(name=voice["name"]), voice["id"])
        return self._samples[voice["id"]]


def b64(data):
    return base64.b64encode(data).decode("ascii")
