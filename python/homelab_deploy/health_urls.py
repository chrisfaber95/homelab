"""Does an app answer? The addresses come from config/health-urls.conf (HL-5, HL-6)."""
import re
import ssl
import time
import urllib.error
import urllib.request

LINE_RE = re.compile(r"(?P<name>[a-z0-9][a-z0-9-]*)\s+(?P<url>https?://\S+)(?:\s+(?P<status>[1-5]\d\d))?")


class HealthUrl:
    """One address and the answer that counts as healthy: the given status, or any 2xx or 3xx."""

    def __init__(self, url, status=None):
        self.url, self.status = url, status

    def problem(self, timeout=5):
        """What is wrong, or None when the app answers as it should."""
        try:
            got = self._ask(timeout)
        except (OSError, ValueError) as e:
            return f"{self.url} does not answer: {getattr(e, 'reason', None) or e}"
        fine = got == self.status if self.status else 200 <= got < 400
        return None if fine else f"{self.url} answers with HTTP {got}"

    def wait(self, seconds, pause=2, clock=time):
        """Give an app that just started this long to answer: None, or the last problem."""
        deadline = clock.monotonic() + seconds
        while (problem := self.problem()) and clock.monotonic() < deadline:
            clock.sleep(pause)
        return problem

    def _ask(self, timeout):
        # No certificate check: these are the box's own addresses, some with a certificate of their own.
        opener = urllib.request.build_opener(urllib.request.HTTPSHandler(context=ssl._create_unverified_context()),
                                             _NoRedirect())
        try:
            with opener.open(self.url, timeout=timeout) as response:
                return response.status
        except urllib.error.HTTPError as e:
            return e.code


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """A redirect is an answer; where it goes is not this app's health."""

    def redirect_request(self, *args):
        return None


def load_health_urls(path):
    """{app: HealthUrl} and the lines that can't be read. No file means no addresses."""
    urls, wrong = {}, []
    lines = path.read_text().splitlines() if path.is_file() else []
    for line in filter(None, (line.split("#", 1)[0].strip() for line in lines)):
        found = LINE_RE.fullmatch(line)
        if found:
            urls[found["name"]] = HealthUrl(found["url"], int(found["status"]) if found["status"] else None)
        else:
            wrong.append(line)
    return urls, wrong
