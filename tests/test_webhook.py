"""homelab-webhook (H-030): signature (missing, wrong, valid), oversize body, unknown event, other paths, unknown repo,
and that a valid hook triggers a hint with only the repo name. A real server on an ephemeral localhost port; the
hint is recorded, nothing is deployed. Run: python3 -m unittest discover -s tests"""
import hashlib
import hmac
import http.client
import importlib.machinery
import importlib.util
import json
import tempfile
import threading
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
loader = importlib.machinery.SourceFileLoader("homelab_webhook", str(ROOT / "bin" / "homelab-webhook"))
spec = importlib.util.spec_from_loader("homelab_webhook", loader)
wh = importlib.util.module_from_spec(spec)
loader.exec_module(wh)

SECRET = b"test-secret-not-real"
REPOS = "# comment\nclaude-dashboard  chrisfaber95/claude-dashboard  service\nhomelab chrisfaber95/homelab sync\n" \
        "homeassistant chrisfaber95/homelab compose\n"


def sign(body, secret=SECRET):
    return "sha256=" + hmac.new(secret, body, hashlib.sha256).hexdigest()


class WebhookTest(unittest.TestCase):
    def setUp(self):
        self.hints = []
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.conf = Path(tmp.name) / "repos.conf"
        self.conf.write_text(REPOS)
        self.srv = wh.make_server(0, SECRET, str(self.conf), hint=self.hints.append)
        self.port = self.srv.server_address[1]
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.addCleanup(self.srv.server_close)
        self.addCleanup(self.srv.shutdown)

    def post(self, body, headers=None, path=wh.PATH, sig=True, event="push"):
        h = {"X-GitHub-Event": event}
        if sig:
            h["X-Hub-Signature-256"] = sig if isinstance(sig, str) else sign(body)
        h.update(headers or {})
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        c.request("POST", path, body, h)
        r = c.getresponse()
        out = r.status, r.read()
        c.close()
        return out

    @staticmethod
    def payload(full_name="chrisfaber95/claude-dashboard", **extra):
        return json.dumps({"repository": {"full_name": full_name}, **extra}).encode()

    def test_missing_signature_is_401(self):
        self.assertEqual(self.post(self.payload(), sig=False)[0], 401)
        self.assertEqual(self.hints, [])

    def test_wrong_signature_is_401(self):
        body = self.payload()
        self.assertEqual(self.post(body, sig=sign(body, b"other-secret"))[0], 401)
        self.assertEqual(self.post(body, sig="sha256=")[0], 401)
        self.assertEqual(self.post(body, sig="not a signature")[0], 401)
        self.assertEqual(self.hints, [])

    def test_valid_signature_triggers_hint_with_only_the_name(self):
        body = self.payload(ref="refs/heads/other", after="deadbeef", workflow_run={"conclusion": "failure"})
        status, _ = self.post(body)
        self.assertEqual(status, 202)
        self.assertEqual(self.hints, ["claude-dashboard"])  # nothing from the payload but the name

    def test_workflow_run_event_is_accepted(self):
        self.assertEqual(self.post(self.payload(), event="workflow_run")[0], 202)
        self.assertEqual(self.hints, ["claude-dashboard"])

    def test_repo_shared_by_two_entries_hints_both(self):
        self.assertEqual(self.post(self.payload("ChrisFaber95/Homelab"))[0], 202)
        self.assertEqual(self.hints, ["homelab", "homeassistant"])

    def test_oversize_body_refused_before_reading(self):
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        c.putrequest("POST", wh.PATH)  # claims a huge body and never sends it: must be refused from the header alone
        c.putheader("Content-Length", str(wh.MAX_BODY + 1))
        c.putheader("X-GitHub-Event", "push")
        c.endheaders()
        self.assertEqual(c.getresponse().status, 413)
        c.close()
        big = b" " * (wh.MAX_BODY + 1)
        self.assertEqual(self.post(big)[0], 413)
        self.assertEqual(self.hints, [])

    def test_unknown_event_refused(self):
        body = self.payload()
        self.assertEqual(self.post(body, event="issues")[0], 400)
        self.assertEqual(self.post(body, event="")[0], 400)
        self.assertEqual(self.hints, [])

    def test_unknown_event_without_signature_is_401_not_400(self):
        self.assertEqual(self.post(self.payload(), sig=False, event="issues")[0], 401)

    def test_ping_answers_without_hint(self):
        self.assertEqual(self.post(b"{}", event="ping")[0], 200)
        self.assertEqual(self.hints, [])

    def test_unknown_repo_changes_nothing(self):
        self.assertEqual(self.post(self.payload("someone/else"))[0], 200)
        self.assertEqual(self.hints, [])

    def test_garbage_payload_refused(self):
        for body in (b"not json", b"[]", b'{"repository": 3}', b'{"repository": {"full_name": 5}}'):
            self.assertEqual(self.post(body)[0], 400, body)
        self.assertEqual(self.hints, [])

    def test_other_paths_and_methods_give_nothing_useful(self):
        for path in ("/", "/api/overview", wh.PATH + "/x", "/github-webhook?x=1"):
            self.assertEqual(self.post(self.payload(), path=path)[0], 404, path)
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        c.request("GET", wh.PATH)
        self.assertEqual(c.getresponse().status, 404)
        c.close()
        self.assertEqual(self.hints, [])

    def test_hint_failure_is_502(self):
        def boom(name):
            raise RuntimeError("no")
        srv = wh.make_server(0, SECRET, str(self.conf), hint=boom)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        self.addCleanup(srv.server_close)
        self.addCleanup(srv.shutdown)
        c = http.client.HTTPConnection("127.0.0.1", srv.server_address[1], timeout=5)
        body = self.payload()
        c.request("POST", wh.PATH, body, {"X-GitHub-Event": "push", "X-Hub-Signature-256": sign(body)})
        self.assertEqual(c.getresponse().status, 502)
        c.close()

    def test_listens_on_localhost_only(self):
        self.assertEqual(self.srv.server_address[0], "127.0.0.1")


if __name__ == "__main__":
    unittest.main()
