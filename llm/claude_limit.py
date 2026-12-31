"""The router's side of Chris's Claude usage limit (HL-7). The inbox backend is the one place that knows it: the router
tells it what every Claude run came to and passes its answer on. Nothing is kept here.
Overridable for tests: ROUTER_LIMIT_URL."""
import json
import os
import sys
import time
import urllib.request

URL = "http://127.0.0.1:8105/api/local/limit"
SOURCE = "router"
MAX_TEXT = 60_000  # characters of a failed run's output; the refusal is one short line
PROBE_MIN_SECONDS = 300
# What the router answers when the backend cannot be asked. Never "not reached": nobody knows.
UNKNOWN = {"state": "unknown", "reached": None, "known": False, "resets_at": None, "since": None, "source": None}


class LimitClient:
    """Reports to the backend and reads the state from it. A backend that is down never breaks a request."""

    def __init__(self, url=None, timeout=5):
        self.url = url or os.environ.get("ROUTER_LIMIT_URL") or URL
        self.timeout = timeout
        self.http = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def state(self):
        return self._call() or dict(UNKNOWN)

    def answered(self):
        """Claude answered: the limit is not reached."""
        self._call({"answered": True})

    def hit(self, stdout, stderr, code):
        """Whether this failed run failed on the usage limit. The backend decides, and remembers it."""
        report = {"stdout": (stdout or "")[-MAX_TEXT:], "stderr": (stderr or "")[-MAX_TEXT:], "exit": code}
        return (self._call(report) or {}).get("limit") is True

    def _call(self, report=None):
        request = urllib.request.Request(self.url)
        if report is not None:
            request.data = json.dumps({"source": SOURCE} | report).encode()
            request.add_header("Content-Type", "application/json")
        try:
            with self.http.open(request, timeout=self.timeout) as response:
                answer = json.load(response)
        except (OSError, ValueError) as e:  # URLError is an OSError
            sys.stderr.write(f"claude limit: the backend could not be asked: {e}\n")
            return None
        return answer if isinstance(answer, dict) else None


class Probe:
    """One tiny Claude call to find out how it is, at most once per PROBE_MIN_SECONDS. The call reports by itself."""

    def __init__(self, ask, clock=time.monotonic):
        self.ask, self.clock, self.last = ask, clock, None

    def run(self):
        now = self.clock()
        if self.last is None or now - self.last >= PROBE_MIN_SECONDS:
            self.last = now
            self.ask()
