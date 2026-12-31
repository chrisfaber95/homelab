"""The router's side of the Claude usage limit (HL-7), against a fake backend and a fake `claude`; nothing real is called.
What the messages mean is tested where it is decided: LimitMessageTest and LimitWatchTest in backend/.
Run: python3 -m unittest discover -s tests"""
import json
import os
import stat
import threading
import unittest
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import test_llm_router as base  # sets the router's environment before the router is imported

router, claude_limit = base.router, base.router.claude_limit
REACHED = claude_limit.UNKNOWN | {"state": "reached", "reached": True, "known": True, "resets_at": "2100-01-01T00:00:00Z"}


def serve(handler):
    server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, f"http://127.0.0.1:{server.server_address[1]}"


class FakeBackend(BaseHTTPRequestHandler):
    """Calls a failed run the limit when its output says so, and keeps the reports."""
    reports, state = [], claude_limit.UNKNOWN

    def do_GET(self):
        self.answer(type(self).state)

    def do_POST(self):
        report = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        type(self).reports.append((self.headers["Content-Type"], report))
        hit = "limit" in report.get("stdout", "") + report.get("stderr", "")
        if hit:
            type(self).state = REACHED
        self.answer(type(self).state | {"limit": hit})

    def answer(self, body):
        data = json.dumps(body).encode()
        self.send_response(200)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *args):
        pass


class UsageLimit(base.RouterCase):
    def setUp(self):
        super().setUp()
        FakeBackend.reports, FakeBackend.state = [], claude_limit.UNKNOWN
        backend, url = serve(FakeBackend)
        self.addCleanup(backend.server_close)
        self.addCleanup(backend.shutdown)
        self.use(claude_limit.LimitClient(url))
        router.BACKENDS["claude"] = self.saved["claude"]
        self.bin = base.TMP / "fake-claude-limit"
        base.write_table(base.TABLE | {"claude": {"command": str(self.bin)}})
        os.utime(base.TMP / "router.json", ns=(5 * 10**18 + id(self) % 10**9, 5 * 10**18 + id(self) % 10**9))

    def use(self, client):
        self.addCleanup(setattr, router, "LIMIT", router.LIMIT)
        self.addCleanup(setattr, router, "PROBE", router.PROBE)
        router.LIMIT, router.PROBE = client, claude_limit.Probe(router.ask_claude)

    def script(self, body):
        self.bin.write_text(f"#!/bin/sh\ncat >/dev/null\n{body}\n")
        self.bin.chmod(self.bin.stat().st_mode | stat.S_IXUSR)

    def refused(self):
        with self.assertRaises(router.RouterError) as caught:
            router.route(base.req(tier="hard"))
        return caught.exception.status, caught.exception.code

    def test_a_refusal_is_reported_and_named_to_the_caller(self):
        self.script("echo 'Claude AI usage limit reached|4102444800'; exit 1")
        self.assertEqual(self.refused(), (429, "claude_limit"))
        content_type, report = FakeBackend.reports[0]
        self.assertEqual(content_type, "application/json")
        self.assertEqual(report, {"source": "router", "stdout": "Claude AI usage limit reached|4102444800\n", "stderr": "",
                                  "exit": 1})

    def test_an_error_document_of_a_run_that_exits_well_is_reported_too(self):
        self.script('echo \'{"is_error":true,"result":"hit your 5-hour limit"}\'')
        self.assertEqual(self.refused(), (429, "claude_limit"))

    def test_another_failure_keeps_its_own_error(self):
        self.script("echo oops >&2; exit 3")
        self.assertEqual(self.refused(), (502, "claude_error"))

    def test_an_answer_is_reported_as_an_answer(self):
        self.script('echo \'{"result":"about the limit","is_error":false}\'')
        router.route(base.req(tier="hard"))
        self.assertEqual([r for _, r in FakeBackend.reports], [{"source": "router", "answered": True}])

    def test_without_the_backend_requests_go_on_and_the_state_is_unknown(self):
        self.use(claude_limit.LimitClient("http://127.0.0.1:1/"))
        self.assertEqual(router.LIMIT.state(), claude_limit.UNKNOWN)
        self.assertIsNone(router.LIMIT.state()["reached"], "unknown is not 'not reached'")
        self.script('echo \'{"result":"fine","is_error":false}\'')
        self.assertEqual(router.route(base.req(tier="hard"))["output"], "fine")
        self.script("echo 'usage limit reached'; exit 1")
        self.assertEqual(self.refused(), (502, "claude_error"))

    def test_only_the_post_spends_a_call_and_never_with_an_api_key(self):
        probed = base.TMP / f"probe-{id(self)}"
        self.script(f"echo \"key=${{ANTHROPIC_API_KEY-unset}}\" >> {probed}; echo 'usage limit reached'; exit 1")
        os.environ["ANTHROPIC_API_KEY"] = "sk-must-not-leak"
        self.addCleanup(os.environ.pop, "ANTHROPIC_API_KEY", None)
        server, url = serve(router.Handler)
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        for path in ("/v1/limit", "/v1/limit?check=1"):
            with urllib.request.urlopen(url + path) as r:
                self.assertEqual(json.load(r)["state"], "unknown")
        self.assertFalse(probed.exists(), "a GET costs nothing")
        for _ in range(2):  # the second one is within the five minutes
            with urllib.request.urlopen(urllib.request.Request(url + "/v1/limit/check", method="POST")) as r:
                self.assertEqual(json.load(r)["state"], "reached")
        self.assertEqual(probed.read_text(), "key=unset\n")

    def test_the_probe_asks_again_after_the_interval(self):
        now, asked = [1000.0], []
        probe = claude_limit.Probe(lambda: asked.append(now[0]), clock=lambda: now[0])
        for step in (0, claude_limit.PROBE_MIN_SECONDS - 1, 1):
            now[0] += step
            probe.run()
        self.assertEqual(asked, [1000.0, 1000.0 + claude_limit.PROBE_MIN_SECONDS])


if __name__ == "__main__":
    unittest.main()
