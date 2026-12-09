#!/usr/bin/env python3
"""homelab voice service (H-033): speech-to-text and text-to-speech on the box, loopback only. docs/voice.md.

  GET  /health                        {"ok": true, ...}
  POST /v1/transcribe[?language=en]   body: one audio clip (webm/opus, ogg, mp4, wav ...)
                                      -> {"understood": true, "text": ...} or {"understood": false, "reason": ...}
  GET  /v1/voices                     the installed voices, each with the URL of a sample clip
  GET  /v1/voices/<id>/sample         audio/wav sample of that voice
  POST /v1/speak                      {"text", "voice"?, "stream"?} -> audio/wav, or with "stream": true NDJSON, one line
                                      per sentence: {"index", "text", "audio": <base64 WAV>}

It binds 127.0.0.1 and also refuses any client that is not on loopback. Uploaded audio is decoded from memory and
never written to a file; nothing about it is logged except its length and the verdict."""
import json
import os
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

sys.path.insert(0, str(Path(__file__).resolve().parent))
import voice_engine as engine  # noqa: E402

LOOPBACK = ("127.0.0.1", "::1", "::ffff:127.0.0.1")
MAX_UPLOAD = 8 * 1024 * 1024    # a push-to-talk clip is a few hundred KB
MAX_TEXT = 5000


def load_config(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def make_handler(transcriber, speaker, cfg):
    class Handler(BaseHTTPRequestHandler):
        server_version = "homelab-voice"

        def log_message(self, fmt, *args):  # request lines only (path and status): never audio or text
            sys.stderr.write("voice: %s %s\n" % (self.command, fmt % args))

        def _send(self, status, body, ctype="application/json"):
            if not isinstance(body, bytes):
                body = json.dumps(body).encode()
            self.send_response(status)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

        def _guard(self):
            if self.client_address[0] not in LOOPBACK:
                self._send(403, {"error": "the voice service answers on loopback only"})
                return False
            return True

        def do_GET(self):
            if not self._guard():
                return
            path = urlparse(self.path).path
            if path == "/health":
                return self._send(200, {"ok": True, "stt_model": cfg["stt"]["model"], "multilingual": True,
                                        "default_language": cfg["stt"]["default_language"],
                                        "voices": len(speaker.voices)})
            if path == "/v1/voices":
                return self._send(200, {"default": speaker.default_voice, "voices": speaker.listing()})
            parts = path.strip("/").split("/")
            if len(parts) == 4 and parts[:2] == ["v1", "voices"] and parts[3] == "sample":
                try:
                    return self._send(200, speaker.sample(parts[2]), "audio/wav")
                except KeyError:
                    return self._send(404, {"error": f"no voice '{parts[2]}'"})
            self._send(404, {"error": "not found"})

        def do_POST(self):
            if not self._guard():
                return
            url = urlparse(self.path)
            try:
                length = int(self.headers.get("Content-Length", ""))
            except ValueError:
                return self._send(411, {"error": "Content-Length is required"})
            if length > MAX_UPLOAD:
                return self._send(413, {"error": f"upload over {MAX_UPLOAD} bytes"})
            body = self.rfile.read(length)
            if url.path == "/v1/transcribe":
                return self._transcribe(body, parse_qs(url.query).get("language", [None])[0])
            if url.path == "/v1/speak":
                return self._speak(body)
            self._send(404, {"error": "not found"})

        def _transcribe(self, body, language):
            try:
                result = transcriber.transcribe(body, language)
            except ValueError as exc:
                return self._send(400, {"error": str(exc)})
            except Exception as exc:  # the engine failed: say so, never "understood"
                sys.stderr.write(f"voice: transcription failed: {type(exc).__name__}\n")
                return self._send(500, {"error": "transcription failed", "understood": False})
            finally:
                body = None  # noqa: F841
            sys.stderr.write(f"voice: transcribed {result['duration_s']} s in {result['ms']} ms, "
                             f"understood={result['understood']}\n")
            self._send(200, result)

        def _speak(self, body):
            try:
                req = json.loads(body)
                text, voice = req["text"], req.get("voice")
                assert isinstance(text, str) and text.strip()
            except (ValueError, KeyError, AssertionError, TypeError):
                return self._send(400, {"error": 'send JSON {"text": "...", "voice": "<id>", "stream": false}'})
            if len(text) > MAX_TEXT:
                return self._send(413, {"error": f"text over {MAX_TEXT} characters"})
            try:
                speaker.voice(voice)
            except KeyError:
                return self._send(404, {"error": f"no voice '{voice}'"})
            if not req.get("stream"):
                return self._send(200, speaker.speak(engine.clean_for_speech(text), voice), "audio/wav")
            self.send_response(200)
            self.send_header("Content-Type", "application/x-ndjson")
            self.send_header("Transfer-Encoding", "chunked")
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            for index, sentence, wav in speaker.speak_sentences(text, voice):
                line = json.dumps({"index": index, "text": sentence, "audio": engine.b64(wav)}).encode() + b"\n"
                self.wfile.write(b"%x\r\n%s\r\n" % (len(line), line))
                self.wfile.flush()
            self.wfile.write(b"0\r\n\r\n")

    return Handler


def build(cfg, data_dir):
    stt = cfg["stt"]
    transcriber = engine.Transcriber(engine.WhisperBackend(stt, data_dir), stt)
    tts = engine.EngineSwitch(engine.PiperBackend(data_dir), engine.KokoroBackend(data_dir, cfg["tts"]["kokoro"]))
    speaker = engine.Speaker(tts, cfg["tts"]["voices"], cfg["tts"]["default_voice"],
                             cfg["tts"]["sample_text"], cfg["tts"].get("sample_text_nl"))
    return transcriber, speaker


def main():
    cfg = load_config(os.environ.get("VOICE_CONFIG", "/usr/local/lib/homelab/config/voice.json"))
    data_dir = os.environ.get("VOICE_DATA", "/var/lib/homelab-voice")
    host = os.environ.get("VOICE_HOST", "127.0.0.1")
    port = int(os.environ.get("VOICE_PORT", cfg["port"]))
    if host not in ("127.0.0.1", "localhost", "::1"):
        sys.exit(f"voice: refusing to listen on {host}: loopback only")
    transcriber, speaker = build(cfg, data_dir)
    httpd = ThreadingHTTPServer((host, port), make_handler(transcriber, speaker, cfg))
    sys.stderr.write(f"voice: listening on {host}:{port}\n")
    httpd.serve_forever()


if __name__ == "__main__":
    main()
