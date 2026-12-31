"""Does an app answer on its address in config/health-urls.conf?"""
import sys

from .commands import StepError
from .health_urls import load_health_urls


class AppHealth:
    def __init__(self, path, wait_seconds):
        self._path, self._wait_seconds = path, wait_seconds

    def url(self, name):
        """A HealthUrl, or None when the app has no address."""
        urls, wrong = load_health_urls(self._path)
        for line in wrong:
            print(f"health-urls.conf: line skipped: {line!r}", file=sys.stderr)
        return urls.get(name)

    def check(self, name):
        """A StepError when the app that just started gives no good answer in time (HL-6)."""
        url = self.url(name)
        problem = url and url.wait(self._wait_seconds)
        if problem:
            raise StepError(problem)
