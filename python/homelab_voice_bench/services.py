"""The services a voice turn uses, called as the backend calls them."""
import json
import os
import re
import subprocess
import tempfile
import urllib.parse
from pathlib import Path

from .backend_sources import ITEMS
from .web import answers, http, post_json


class VoiceService:
    def __init__(self, url, voice=""):
        self.url, self._voice = url, voice

    def is_up(self):
        return answers(f"{self.url}/health", timeout=10)

    def speak(self, text):
        body = {"text": text} | ({"voice": self._voice} if self._voice else {})
        return post_json(f"{self.url}/v1/speak", body, 120)

    def transcribe(self, clip):
        return json.loads(http("POST", f"{self.url}/v1/transcribe", clip, {"Content-Type": "audio/wav"}, 120)[1])


class LocalModel:
    """Ollama, with the prompt and options of HomeIntent/OllamaModel."""

    def __init__(self, url, name, num_ctx, system):
        self.name = name
        self.url, self._num_ctx, self._system = url, num_ctx, system

    def is_up(self):
        return answers(f"{self.url}/api/tags", timeout=10)

    def ask(self, message):
        """Ollama's answer, with its own counters."""
        body = {"model": self.name, "stream": False, "format": "json",
                "options": {"temperature": 0, "num_ctx": self._num_ctx, "num_predict": 200},
                "messages": [{"role": "system", "content": self._system},
                             {"role": "user", "content": f"{ITEMS}\nMessage: {message}"}]}
        return json.loads(post_json(f"{self.url}/api/chat", body, 300))


class BoxNotes:
    """What ClaudeVoiceAnswerer.notes puts in the prompt: the health checks and the private search's answer."""

    def __init__(self, health_script, search_url):
        self._health_script, self._search_url = health_script, search_url

    def about(self, question):
        health = subprocess.run([str(self._health_script)], capture_output=True, text=True, timeout=60).stdout
        status, data = http("GET", f"{self._search_url}/v1/ask?q=" + urllib.parse.quote(question), timeout=300)
        found = json.loads(data).get("answer", "") if status == 200 else ""
        return ("Health checks:\n" + health + "Running, queued and waiting tasks:\nnone\n"
                "Draft briefs waiting for Chris to approve:\n- H-016 Chat\n"
                + (f"Private search says: {found}\n" if found else ""))


class ClaudeRun:
    """The route runner's own call, with a throwaway runner home so nothing of the box's share folder is touched."""

    def __init__(self, task_script, system):
        self._task_script, self._system = task_script, system

    def ask(self, prompt):
        with tempfile.TemporaryDirectory(prefix="voice-bench-") as home:
            run = Path(home) / "share/r900000"
            run.mkdir(parents=True)
            (run / "prompt.txt").write_text(prompt)
            (run / "system.txt").write_text(self._system)
            out = subprocess.run([str(self._task_script), "route", "r900000"], capture_output=True, text=True,
                                 timeout=300, env={**os.environ, "INBOX_RUNNER_HOME": home}).stdout
        doc = json.JSONDecoder().raw_decode(out[out.index("{"):])[0]
        if doc.get("is_error") or not str(doc.get("result", "")).strip():
            raise RuntimeError(f"Claude gave no answer: {str(doc.get('result'))[:100]}")
        return doc["result"].strip()


def first_sentence(text):
    m = re.match(r"(.+?[.!?])(\s|$)", text.strip(), re.S)
    return (m.group(1) if m else text).strip()


def tokens_per_second(answer):
    return answer["eval_count"] / (answer["eval_duration"] / 1e9)
