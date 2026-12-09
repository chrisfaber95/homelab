"""Voice service (H-033): the 'not understood' verdicts, the audio-deletion rule, sentence splitting, the voice list and
the loopback-only filter. A fake recogniser and a fake Piper stand in for the models, so no model, GPU or network is
needed. One extra test runs the real engines when VOICE_TEST_DATA points at an installed data directory.
Run: python3 -m unittest discover -s tests"""
import builtins
import io
import json
import math
import os
import random
import struct
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
import wave
from http.server import ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "voice"))
import voice_engine as engine  # noqa: E402
import voice_server as server  # noqa: E402

CFG = json.loads((ROOT / "config" / "voice.json").read_text())


def wav(samples, rate=16000):
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(struct.pack(f"<{len(samples)}h", *samples))
    return buf.getvalue()


def tone(seconds, amp=8000, rate=16000):
    return wav([int(amp * math.sin(2 * math.pi * 220 * i / rate)) for i in range(int(seconds * rate))])


def silence(seconds):
    return wav([0] * int(seconds * 16000))


def hiss(seconds, amp=200):
    rnd = random.Random(7)
    return wav([rnd.randint(-amp, amp) for _ in range(int(seconds * 16000))])


class FakeWhisper:
    """Says 'lights red' for any clip that is loud enough; reports noise (no text) when told to."""

    def __init__(self, text="lights red"):
        self.text, self.calls, self.fail = text, [], False

    def run(self, samples, language):
        self.calls.append((len(samples), language))
        if self.fail:
            raise RuntimeError("model crashed")
        return self.text, language or "en", []


class FakePiper:
    def __init__(self):
        self.calls = []

    def synthesize(self, voice, text):
        self.calls.append((voice["id"], text))
        return 22050, b"\x01\x00" * 2205  # 0.1 s


def make_server(backend):
    transcriber = engine.Transcriber(backend, CFG["stt"])
    speaker = engine.Speaker(FakePiper(), CFG["tts"]["voices"], CFG["tts"]["default_voice"], CFG["tts"]["sample_text"],
                              CFG["tts"].get("sample_text_nl"))
    httpd = ThreadingHTTPServer(("127.0.0.1", 0), server.make_handler(transcriber, speaker, CFG))
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    return httpd, speaker


def call(httpd, path, body=None):
    url = f"http://127.0.0.1:{httpd.server_address[1]}{path}"
    try:
        with urllib.request.urlopen(urllib.request.Request(url, data=body), timeout=10) as r:
            return r.status, r.headers.get("Content-Type"), r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.headers.get("Content-Type"), e.read()


class NotUnderstoodTest(unittest.TestCase):
    def setUp(self):
        self.backend = FakeWhisper()
        self.t = engine.Transcriber(self.backend, CFG["stt"])

    def assertNo(self, data, reason):
        r = self.t.transcribe(data)
        self.assertFalse(r["understood"])
        self.assertEqual(r["reason"], reason)
        self.assertEqual(r["text"], "")
        self.assertTrue(r["message"])
        return r

    def test_silence(self):
        self.assertNo(silence(2.0), "silence")

    def test_near_silence_under_the_threshold(self):
        self.assertNo(hiss(2.0, amp=40), "silence")

    def test_too_short(self):
        self.assertNo(tone(0.2), "too_short")
        self.assertNo(wav([]), "too_short")

    def test_silence_and_too_short_never_reach_the_model(self):
        self.t.transcribe(silence(2.0))
        self.t.transcribe(tone(0.2))
        self.assertEqual(self.backend.calls, [])

    def test_noise_the_model_finds_no_words_in(self):
        self.backend.text = ""
        self.assertNo(hiss(2.0, amp=4000), "noise")
        self.backend.text = " . "
        self.assertNo(hiss(2.0, amp=4000), "noise")

    def test_not_audio(self):
        self.assertNo(b"this is not audio", "unreadable")
        self.assertNo(b"", "unreadable")
        self.assertEqual(self.backend.calls, [])

    def test_speech_is_understood(self):
        r = self.t.transcribe(tone(1.0))
        self.assertTrue(r["understood"])
        self.assertEqual(r["text"], "lights red")
        self.assertEqual(self.backend.calls[0][1], "en")

    def test_language_is_a_parameter_so_dutch_needs_no_other_model(self):
        self.t.transcribe(tone(1.0), "nl")
        self.t.transcribe(tone(1.0), "auto")
        self.assertEqual([c[1] for c in self.backend.calls], ["nl", None])
        with self.assertRaises(ValueError):
            self.t.transcribe(tone(1.0), "../etc")

    def test_stereo_and_other_rates_are_decoded(self):
        buf = io.BytesIO()
        with wave.open(buf, "wb") as w:
            w.setnchannels(2)
            w.setsampwidth(2)
            w.setframerate(48000)
            w.writeframes(struct.pack("<2h", 6000, 6000) * 48000)
        samples = engine.decode(buf.getvalue())
        self.assertAlmostEqual(len(samples), 16000, delta=2)

    def test_model_is_multilingual(self):
        self.assertNotIn(".en", CFG["stt"]["repo"])
        self.assertNotIn(".en", CFG["stt"]["model"])


class AudioDeletionTest(unittest.TestCase):
    """After 10 transcriptions no audio of them exists anywhere the service writes: it writes nothing at all."""

    def test_ten_turns_leave_no_file_and_open_none_for_writing(self):
        backend = FakeWhisper()
        httpd, _ = make_server(backend)
        self.addCleanup(httpd.shutdown)
        with tempfile.TemporaryDirectory() as tmp, tempfile.TemporaryDirectory() as data:
            old_tmp, tempfile.tempdir = tempfile.tempdir, tmp
            self.addCleanup(setattr, tempfile, "tempdir", old_tmp)
            writes = []
            real_open, real_os_open = builtins.open, os.open

            def spy_open(file, mode="r", *a, **kw):
                if any(c in mode for c in "wax+"):
                    writes.append(("open", str(file)))
                return real_open(file, mode, *a, **kw)

            def spy_os_open(path, flags, *a, **kw):
                if flags & (os.O_WRONLY | os.O_RDWR | os.O_CREAT):
                    writes.append(("os.open", str(path)))
                return real_os_open(path, flags, *a, **kw)

            clips = [tone(1.0), silence(2.0), tone(0.2), hiss(2.0, 4000), b"junk"] * 2
            builtins.open, os.open = spy_open, spy_os_open
            try:
                for clip in clips:
                    status, _, _ = call(httpd, "/v1/transcribe", clip)
                    self.assertEqual(status, 200)
                backend.fail = True  # and a failing recognition
                status, _, body = call(httpd, "/v1/transcribe", tone(1.0))
                self.assertEqual(status, 500)
                self.assertFalse(json.loads(body)["understood"])
            finally:
                builtins.open, os.open = real_open, real_os_open
            self.assertEqual(writes, [])
            self.assertEqual(list(Path(tmp).rglob("*")), [])
            self.assertEqual(list(Path(data).rglob("*")), [])
        self.assertEqual(len(clips), 10)

    def test_the_unit_has_no_writable_path(self):
        unit = (ROOT / "systemd" / "homelab-voice.service").read_text()
        for line in unit.splitlines():
            self.assertFalse(line.startswith("ReadWritePaths"), "the voice unit must not write anywhere")
        self.assertIn("ProtectSystem=strict", unit)
        self.assertIn("PrivateTmp=yes", unit)
        self.assertIn("IPAddressDeny=any", unit)

    def test_service_code_never_writes_files(self):
        for name in ("voice_engine.py", "voice_server.py"):
            src = (ROOT / "voice" / name).read_text()
            for bad in ("tempfile", "NamedTemporary", "mkstemp", "write_bytes", "write_text", "shutil", "os.open"):
                self.assertNotIn(bad, src, f"{name} uses {bad}")
        # the only open() is the config read in server.load_config
        self.assertEqual((ROOT / "voice" / "voice_engine.py").read_text().count(" open("), 0)
        self.assertEqual((ROOT / "voice" / "voice_server.py").read_text().count("open("), 1)


class SentenceTest(unittest.TestCase):
    def test_splits_on_sentence_ends(self):
        self.assertEqual(engine.split_sentences("One. Two! Three? Four"), ["One.", "Two!", "Three?", "Four"])

    def test_abbreviations_and_decimals_stay_together(self):
        self.assertEqual(engine.split_sentences("Ask Dr. Who about 3.5 volts. Done."),
                         ["Ask Dr. Who about 3.5 volts.", "Done."])

    def test_markdown_is_not_read_out(self):
        self.assertEqual(engine.split_sentences("**Done** with `code`.\n\nNext."), ["Done with code.", "Next."])

    def test_long_sentences_are_cut(self):
        parts = engine.split_sentences("word, " * 100, max_chars=100)
        self.assertGreater(len(parts), 3)
        self.assertTrue(all(len(p) <= 100 for p in parts))

    def test_nothing_to_say(self):
        self.assertEqual(engine.split_sentences(" ... \n "), [])


class KokoroConfigTest(unittest.TestCase):
    """H-037: Kokoro voices are English only, Piper keeps Dutch, and each voice reaches its own engine."""

    def test_kokoro_voices_are_english_and_name_a_kokoro_voice(self):
        kokoro = [v for v in CFG["tts"]["voices"] if v.get("engine") == "kokoro"]
        self.assertGreaterEqual(len(kokoro), 3)
        for v in kokoro:
            self.assertTrue(v["language"].startswith("en_"), v["id"])
            self.assertTrue(v["id"].startswith("kokoro-") and v["kokoro_voice"], v["id"])
        self.assertTrue(any(v["language"].startswith("nl_") and v.get("engine", "piper") == "piper" for v in CFG["tts"]["voices"]))
        for key in ("model_sha256", "voices_sha256"):
            self.assertRegex(CFG["tts"]["kokoro"][key], r"^[0-9a-f]{64}$")

    def test_the_piper_voices_keep_their_pins(self):
        for v in CFG["tts"]["voices"]:
            if v.get("engine", "piper") == "piper":
                self.assertRegex(v["sha256"], r"^[0-9a-f]{64}$")

    def test_each_voice_goes_to_its_engine(self):
        piper, kokoro = FakePiper(), FakePiper()
        switch = engine.EngineSwitch(piper, kokoro)
        switch.synthesize({"id": "en_GB-alan-medium"}, "one")
        switch.synthesize({"id": "kokoro-bm_george", "engine": "kokoro"}, "two")
        switch.synthesize({"id": "nl_NL-pim-medium", "language": "nl_NL"}, "drie")
        self.assertEqual(piper.calls, [("en_GB-alan-medium", "one"), ("nl_NL-pim-medium", "drie")])
        self.assertEqual(kokoro.calls, [("kokoro-bm_george", "two")])

    def test_the_default_voice_stays_piper_alan_in_the_inbox_conf(self):
        conf = (Path(__file__).resolve().parent.parent / "config/inbox.conf").read_text()
        self.assertIn('VOICE_DEFAULT_EN="en_GB-alan-medium"', conf)


class HttpTest(unittest.TestCase):
    def setUp(self):
        self.httpd, self.speaker = make_server(FakeWhisper())
        self.addCleanup(self.httpd.shutdown)

    def test_english_and_dutch_voices_each_with_a_sample(self):
        _, _, body = call(self.httpd, "/v1/voices")
        voices = json.loads(body)["voices"]
        self.assertGreaterEqual(len([v for v in voices if v["language"].startswith("en_")]), 3)
        self.assertIn("en_GB-alan-medium", [v["id"] for v in voices])
        self.assertGreaterEqual(len([v for v in voices if v["language"] == "nl_NL"]), 1)
        for v in voices:
            self.assertRegex(v["language"], r"^(en|nl)_")
            status, ctype, sample = call(self.httpd, v["sample_url"])
            self.assertEqual((status, ctype), (200, "audio/wav"))
            with wave.open(io.BytesIO(sample)) as w:
                self.assertGreater(w.getnframes(), 0)

    def test_dutch_voice_reads_the_dutch_sample_line(self):
        call(self.httpd, "/v1/voices/nl_NL-pim-medium/sample")
        call(self.httpd, "/v1/voices/en_GB-alan-medium/sample")
        spoken = [c[1] for c in self.speaker.backend.calls]
        self.assertTrue(spoken[0].startswith("Hallo, ik ben Pim"), spoken)
        self.assertTrue(spoken[1].startswith("Hello, I am Alan"), spoken)

    def test_voice_samples_are_kept_in_memory(self):
        call(self.httpd, "/v1/voices/en_GB-alan-medium/sample")
        call(self.httpd, "/v1/voices/en_GB-alan-medium/sample")
        self.assertEqual(len(self.speaker.backend.calls), 1)

    def test_unknown_voice(self):
        self.assertEqual(call(self.httpd, "/v1/voices/nope/sample")[0], 404)
        body = json.dumps({"text": "Hi.", "voice": "nope"}).encode()
        self.assertEqual(call(self.httpd, "/v1/speak", body)[0], 404)

    def test_speak_whole_text_in_the_chosen_voice(self):
        body = json.dumps({"text": "Hello there.", "voice": "en_US-ryan-medium"}).encode()
        status, ctype, audio = call(self.httpd, "/v1/speak", body)
        self.assertEqual((status, ctype), (200, "audio/wav"))
        self.assertEqual(self.speaker.backend.calls, [("en_US-ryan-medium", "Hello there.")])

    def test_speak_sentence_by_sentence(self):
        body = json.dumps({"text": "First one. Second one. Third one.", "stream": True}).encode()
        status, ctype, raw = call(self.httpd, "/v1/speak", body)
        self.assertEqual((status, ctype), (200, "application/x-ndjson"))
        lines = [json.loads(ln) for ln in raw.decode().splitlines()]
        self.assertEqual([ln["text"] for ln in lines], ["First one.", "Second one.", "Third one."])
        self.assertEqual([ln["index"] for ln in lines], [0, 1, 2])
        for ln in lines:
            import base64
            with wave.open(io.BytesIO(base64.b64decode(ln["audio"]))) as w:
                self.assertGreater(w.getnframes(), 0)

    def test_first_sentence_is_synthesised_before_the_rest(self):
        gen = self.speaker.speak_sentences("One. Two. Three.")
        next(gen)
        self.assertEqual(len(self.speaker.backend.calls), 1)

    def test_bad_requests(self):
        self.assertEqual(call(self.httpd, "/v1/speak", b"{}")[0], 400)
        self.assertEqual(call(self.httpd, "/v1/speak", b"not json")[0], 400)
        self.assertEqual(call(self.httpd, "/v1/transcribe?language=%2e%2e", tone(1.0))[0], 400)
        self.assertEqual(call(self.httpd, "/nope")[0], 404)

    def test_transcribe_verdict_over_http(self):
        _, _, body = call(self.httpd, "/v1/transcribe", silence(1.5))
        self.assertEqual(json.loads(body)["reason"], "silence")
        _, _, body = call(self.httpd, "/v1/transcribe?language=nl", tone(1.0))
        self.assertEqual(json.loads(body)["language"], "nl")

    def test_only_loopback_clients(self):
        handler = server.make_handler(None, None, CFG).__new__(server.make_handler(None, None, CFG))
        sent = []
        handler._send = lambda status, body, ctype="application/json": sent.append(status)
        for address, allowed in (("127.0.0.1", True), ("::1", True), ("100.85.70.34", False), ("192.168.1.5", False)):
            handler.client_address = (address, 5000)
            sent.clear()
            self.assertEqual(handler._guard(), allowed, address)
            self.assertEqual(sent, [] if allowed else [403])

    def test_refuses_a_non_loopback_bind(self):
        env = dict(os.environ, VOICE_HOST="0.0.0.0", VOICE_CONFIG=str(ROOT / "config" / "voice.json"))
        import subprocess
        r = subprocess.run([sys.executable, str(ROOT / "voice" / "voice_server.py")], env=env, capture_output=True, text=True,
                           timeout=20)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("loopback only", r.stderr)


@unittest.skipUnless(os.environ.get("VOICE_TEST_DATA"), "VOICE_TEST_DATA (an installed data directory) is not set")
class RealEnginesTest(unittest.TestCase):
    def test_speech_round_trip(self):
        data = os.environ["VOICE_TEST_DATA"]
        transcriber, speaker = server.build(CFG, data)
        clip = speaker.speak("Lights red.", "en_US-lessac-medium")
        result = transcriber.transcribe(clip)
        self.assertTrue(result["understood"])
        self.assertIn("red", result["text"].lower())
        self.assertFalse(transcriber.transcribe(silence(2.0))["understood"])


if __name__ == "__main__":
    unittest.main()
