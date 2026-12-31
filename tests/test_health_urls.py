"""config/health-urls.conf and the answers it accepts (HL-5, HL-6). Run: python3 -m unittest discover -s tests"""
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "python"))
from homelab_deploy.health_urls import HealthUrl, load_health_urls  # noqa: E402


class Clock:
    def __init__(self):
        self.now = 0

    def monotonic(self):
        return self.now

    def sleep(self, seconds):
        self.now += seconds


class Answers(unittest.TestCase):
    def ask(self, status, want=None):
        with mock.patch.object(HealthUrl, "_ask", return_value=status):
            return HealthUrl("http://x/", want).problem()

    def test_2xx_and_3xx_are_fine(self):
        self.assertEqual([self.ask(s) for s in (200, 204, 302)], [None] * 3)
        self.assertIn("HTTP 404", self.ask(404))
        self.assertIn("HTTP 503", self.ask(503))

    def test_given_status_is_the_only_good_one(self):
        self.assertIsNone(self.ask(403, want=403))
        self.assertIn("HTTP 200", self.ask(200, want=403))

    def test_no_connection(self):
        self.assertIn("does not answer", HealthUrl("http://127.0.0.1:1/").problem())

    def test_wait_gives_a_slow_app_time(self):
        with mock.patch.object(HealthUrl, "_ask", side_effect=[OSError("refused"), 503, 200]):
            self.assertIsNone(HealthUrl("http://x/").wait(60, clock=Clock()))

    def test_wait_ends(self):
        clock = Clock()
        with mock.patch.object(HealthUrl, "_ask", return_value=503):
            self.assertIn("HTTP 503", HealthUrl("http://x/").wait(60, clock=clock))
        self.assertEqual(clock.now, 60)


class Config(unittest.TestCase):
    def test_every_line_in_the_repo_is_readable_and_names_a_known_app(self):
        urls, wrong = load_health_urls(ROOT / "config" / "health-urls.conf")
        lines = (line.split() for line in (ROOT / "config" / "repos.conf").read_text().splitlines())
        apps = {words[0] for words in lines if len(words) == 3 and words[2] in ("service", "compose")}
        self.assertEqual(wrong, [])
        self.assertEqual(set(urls), apps)

    def test_bad_line_is_reported_and_the_rest_stays(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "urls.conf"
            path.write_text("# comment\na http://a/ 403 # why\nb ftp://b/\n")
            urls, wrong = load_health_urls(path)
        self.assertEqual((list(urls), urls["a"].status, wrong), (["a"], 403, ["b ftp://b/"]))

    def test_no_file_means_no_addresses(self):
        self.assertEqual(load_health_urls(Path("/nonexistent")), ({}, []))


if __name__ == "__main__":
    unittest.main()
