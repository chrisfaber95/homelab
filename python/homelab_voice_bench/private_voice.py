"""A throwaway voice service on a free loopback port, started from this repo's code (not the installed one)."""
import os
import socket
import subprocess
import time
from pathlib import Path

from .web import answers, post_json


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class PrivateVoice:
    def __init__(self, python, server, data, config):
        self._url = f"http://127.0.0.1:{(port := free_port())}"
        env = {**os.environ, "VOICE_HOST": "127.0.0.1", "VOICE_PORT": str(port), "VOICE_CONFIG": config,
               "VOICE_DATA": data, "HF_HUB_OFFLINE": "1", "OMP_NUM_THREADS": "4"}
        self._process = subprocess.Popen([python, str(server)], env=env, stdout=subprocess.DEVNULL,
                                         stderr=subprocess.DEVNULL)
        for _ in range(100):
            if answers(f"{self._url}/health"):
                return
            time.sleep(0.1)
        self.stop()
        raise SystemExit("the private voice service did not start")

    def first_sound(self, voice, text):
        """Seconds for one POST /v1/speak to return its audio (the first sentence of a reply, one WAV)."""
        start = time.monotonic()
        post_json(f"{self._url}/v1/speak", {"text": text, "voice": voice}, 120)
        return time.monotonic() - start

    def rss_mb(self):
        for line in Path(f"/proc/{self._process.pid}/status").read_text().splitlines():
            if line.startswith("VmRSS"):
                return int(line.split()[1]) / 1024
        return 0.0

    def stop(self):
        self._process.terminate()
        self._process.wait(timeout=20)
