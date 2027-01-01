"""Contract tests against a running Java inbox (H-020): what `backend/openapi.yaml` says about the chat door
(`/api/chat/*`), `/api/overview`, `/api/live`, `/api/log/*`, `/api/skills` and `/api/memory*`: status codes, response shape
(checked against the schema of the spec when PyYAML is installed), content type and error bodies. Nothing here arranges
state: that is for the Java suite (docs/inbox-test-coverage.md).

INBOX_CONTRACT_BASE_URL
    The Java inbox to test, for example http://127.0.0.1:8105 or the staging port. Not set: the tests that talk to a server
    are skipped. Optional: INBOX_CONTRACT_CHAT_TOKEN, the bearer token of a chat client with the `read` permission,
    enables the chat-door checks that need a valid token. The tests only read: their POSTs have no valid token.
    INBOX_CONTRACT_FACADE_SECRET: the shared secret of the Java backend (H-023 B6), sent as X-Inbox-Facade on every
    request; set it when INBOX_CONTRACT_BASE_URL is the backend itself (http://127.0.0.1:8130).

Run: INBOX_CONTRACT_BASE_URL=http://127.0.0.1:PORT python3 tests/test_inbox_contract.py
"""
import http.client
import json
import os
import re
import unittest
import urllib.parse
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
EXTERNAL = os.environ.get("INBOX_CONTRACT_BASE_URL", "").rstrip("/")
EXTERNAL_TOKEN = os.environ.get("INBOX_CONTRACT_CHAT_TOKEN", "")
FACADE_SECRET = os.environ.get("INBOX_CONTRACT_FACADE_SECRET", "")
SPEC_FILE = ROOT / "backend/openapi.yaml"
JSON_UTF8, JSON_PLAIN = "application/json; charset=utf-8", "application/json"

try:
    import yaml
    SPEC = yaml.safe_load(SPEC_FILE.read_text())
except ImportError:  # the shape checks against the spec are skipped; the explicit asserts below still run
    SPEC = None

# --- a small JSON-schema check for the subset of OpenAPI 3.0 the spec uses -------------------------------------------
TYPES = {"object": dict, "array": list, "string": str, "boolean": bool, "integer": int, "number": (int, float)}


def resolve(node):
    while isinstance(node, dict) and "$ref" in node:
        target = SPEC
        for part in node["$ref"].lstrip("#/").split("/"):
            target = target[part]
        node = target
    return node


def violations(schema, value, where="body"):
    schema = resolve(schema)
    if not isinstance(schema, dict):  # a few leaves in the spec are descriptions, not schemas
        return []
    if value is None and schema.get("nullable"):
        return []
    if "oneOf" in schema:
        options = [violations(s, value, where) for s in schema["oneOf"]]
        return [] if any(not o for o in options) else [f"{where}: matches none of oneOf ({options})"]
    out = []
    kind = schema.get("type")
    if kind and not (isinstance(value, TYPES[kind]) and not (kind in ("integer", "number") and isinstance(value, bool))):
        return [f"{where}: expected {kind}, got {type(value).__name__} {value!r:.60}"]
    if "enum" in schema and value not in schema["enum"]:
        out.append(f"{where}: {value!r} is not one of {schema['enum']}")
    if isinstance(value, str):
        if "pattern" in schema and not re.search(schema["pattern"], value):
            out.append(f"{where}: {value!r} does not match {schema['pattern']}")
        if "maxLength" in schema and len(value) > schema["maxLength"]:
            out.append(f"{where}: longer than {schema['maxLength']}")
    if isinstance(value, dict):
        out += [f"{where}: missing '{k}'" for k in schema.get("required", []) if k not in value]
        for k, sub in schema.get("properties", {}).items():
            if k in value:
                out += violations(sub, value[k], f"{where}.{k}")
    if isinstance(value, list) and "items" in schema:
        for i, item in enumerate(value):
            out += violations(schema["items"], item, f"{where}[{i}]")
    return out


class Reply:
    def __init__(self, status, headers, raw):
        self.status, self.headers, self.raw = status, headers, raw
        self.ctype = re.sub(r";\s*", "; ", headers.get("Content-Type", ""))  # Tomcat writes "type;charset=utf-8"
        try:
            self.body = json.loads(raw) if "json" in self.ctype else raw.decode()
        except ValueError:
            self.body = raw.decode(errors="replace")

    def __repr__(self):
        return f"<{self.status} {self.ctype} {self.raw[:200]!r}>"


class Contract(unittest.TestCase):
    """Base: the HTTP client and the spec check."""

    @classmethod
    def setUpClass(cls):
        if not EXTERNAL:
            raise unittest.SkipTest("set INBOX_CONTRACT_BASE_URL to the Java inbox to run the contract tests")
        u = urllib.parse.urlsplit(EXTERNAL)
        cls.host, cls.port = u.hostname, u.port or 80

    # -- calling --
    def call(self, method, path, body=None, headers=None, raw=None):
        c = http.client.HTTPConnection(self.host, self.port, timeout=15)
        data = raw if raw is not None else (json.dumps(body) if body is not None else None)
        headers = {**(headers or {}), **({"X-Inbox-Facade": FACADE_SECRET} if EXTERNAL and FACADE_SECRET else {})}
        c.request(method, path, data, headers)
        r = c.getresponse()
        reply = Reply(r.status, dict(r.getheaders()), r.read())
        c.close()
        return reply

    def chat(self, method, path, body=None, token="discord", raw=None):
        headers = {"Authorization": f"Bearer {token if token.startswith('tok-') or EXTERNAL else 'tok-' + token}"} if token else {}
        return self.call(method, path, body, headers, raw)

    # -- the spec --
    def conforms(self, reply, spec_path, method, expect=None, ctype=None):
        """The status is documented for this operation and the body matches its schema; `expect` pins the status."""
        if expect is not None:
            self.assertEqual(reply.status, expect, reply)
        if SPEC is None:
            return reply
        op = SPEC["paths"][spec_path][method.lower()]
        responses = op["responses"]
        self.assertIn(str(reply.status), responses, f"{method} {spec_path}: status {reply.status} is not in the spec: {reply}")
        content = resolve(responses[str(reply.status)]).get("content") or {}
        if "json" in reply.ctype and content:
            wanted = ctype or next(iter(content))  # the spec lists one JSON entry; forge's log is utf-8 under plain JSON
            same = lambda c: c.replace(" ", "").lower()  # noqa: E731  `;charset=` and `; charset=` are one media type
            self.assertEqual(same(reply.ctype), same(wanted), f"{method} {spec_path} {reply.status}: content type")
            schema = (content.get(wanted) or next(iter(content.values()))).get("schema", {})
            self.assertEqual(violations(schema, reply.body), [], f"{spec_path} {reply}")
        elif content:  # an HTML page where the spec says HTML
            self.assertTrue(reply.ctype.startswith("text/html"), reply)
        return reply

    def error(self, reply, status, text=None, starts=None):
        self.assertEqual(reply.status, status, reply)
        self.assertEqual(reply.ctype, JSON_UTF8)
        self.assertEqual(list(reply.body)[:1], ["error"], reply)
        if text is not None:
            self.assertEqual(reply.body["error"], text)
        if starts is not None:
            self.assertTrue(reply.body["error"].startswith(starts), reply)
        return reply


# =====================================================================================================================
class ChatDoor(Contract):
    def test_a_missing_or_unknown_token_is_401_on_every_route(self):
        for method, path in (("GET", "/api/chat/state"), ("GET", "/api/chat/entries"), ("POST", "/api/chat/entries"),
                             ("POST", "/api/chat/action"), ("GET", "/api/chat/action"), ("POST", "/api/chat/state")):
            for token in (None, "tok-nobody"):
                r = self.chat(method, path, {} if method == "POST" else None, token=token)
                self.error(r, 401, "unknown client or token")
                self.conforms(r, path, method)

    def test_state(self):
        if EXTERNAL and not EXTERNAL_TOKEN:
            self.skipTest("set INBOX_CONTRACT_CHAT_TOKEN to run this against INBOX_CONTRACT_BASE_URL")
        r = self.conforms(self.chat("GET", "/api/chat/state", token=EXTERNAL_TOKEN or "discord"), "/api/chat/state", "get", 200,
                          JSON_UTF8)
        self.assertEqual(set(r.body), {"discord", "discord_approvals"})
        self.assertTrue(all(isinstance(v, bool) for v in r.body.values()))

    def test_entries_read_with_an_external_token(self):
        if not EXTERNAL_TOKEN:
            self.skipTest("set INBOX_CONTRACT_CHAT_TOKEN to run this against INBOX_CONTRACT_BASE_URL")
        r = self.conforms(self.chat("GET", "/api/chat/entries", token=EXTERNAL_TOKEN), "/api/chat/entries", "get", 200, JSON_UTF8)
        self.assertEqual(set(r.body), {"entries", "next"})


# =====================================================================================================================
class MovedReads(Contract):
    """The read routes that moved from Python to Java (H-024 M1): `/api/overview`, `/api/live` and `/api/log/*`. The
    answers are checked against the spec, not against data."""

    def test_overview(self):
        r = self.conforms(self.call("GET", "/api/overview"), "/api/overview", "get", 200, JSON_UTF8)
        self.assertEqual(set(r.body), {"status", "live", "timeline", "changes", "services", "forge_link", "switches",
                                       "usage", "health"})
        self.assertIn(r.body["status"]["class"], ("ok", "attention", "bad"))
        self.assertEqual(len(r.body["usage"]["days"]), 7)
        self.assertEqual(r.body["timeline"]["now_x"], 70.0)
        self.assertEqual(r.headers.get("Cache-Control"), "no-store")

    def test_live(self):
        r = self.conforms(self.call("GET", "/api/live"), "/api/live", "get", 200, JSON_PLAIN)
        self.assertEqual(set(r.body), {"items", "queued", "activity"})
        self.assertEqual(r.ctype, JSON_PLAIN)  # no charset, as before
        for item in r.body["items"]:
            self.assertEqual(violations({"$ref": "#/components/schemas/LiveItem"}, item) if SPEC else [], [])

    def test_a_log_that_does_not_exist_is_empty_and_done(self):
        for key in ("t424242", "r424242"):
            r = self.conforms(self.call("GET", f"/api/log/{key}"), "/api/log/{key}", "get", 200, JSON_PLAIN)
            self.assertEqual(r.body, {"lines": [], "next": 0, "done": True})
        r = self.call("GET", "/api/log/t424242?from=-5")  # a negative offset is 0
        self.assertEqual(r.body, {"lines": [], "next": 0, "done": True})
        r = self.call("GET", "/api/log/t424242?from=")  # a blank one counts as missing
        self.assertEqual(r.status, 200)

    def test_other_keys_are_not_found(self):
        for path in ("/api/log/t", "/api/log/x1", "/api/log/t1/extra", "/api/log/T1"):
            r = self.conforms(self.call("GET", path), "/api/log/{key}", "get", 404)
            self.assertEqual((r.ctype.replace(" ", ""), r.body), (JSON_UTF8.replace(" ", ""), {"error": "Not found."}), path)

    def test_from_must_be_a_number(self):
        for key in ("t1", "r1", "f1"):
            r = self.conforms(self.call("GET", f"/api/log/{key}?from=abc"), "/api/log/{key}", "get", 400)
            self.assertEqual((r.ctype.replace(" ", ""), r.body), (JSON_UTF8.replace(" ", ""), {"error": "from must be a number"}), key)

    def test_the_log_of_forge_is_a_chunk_or_a_502(self):
        r = self.call("GET", "/api/log/f1?from=3")
        self.assertIn(r.status, (200, 502), r)
        self.conforms(r, "/api/log/{key}", "get", r.status, JSON_UTF8)  # forge's chunk is utf-8 under plain JSON in the spec


# =====================================================================================================================
class MovedMemoryAndSkills(Contract):
    """The skills and memory reads that moved from Python to Java (H-024 M2): `/api/skills`, `/api/memory` and
    `/api/memory/e/<id>`. Checked against the spec, not against data."""

    def test_skills(self):
        r = self.conforms(self.call("GET", "/api/skills"), "/api/skills", "get", 200, JSON_UTF8)
        self.assertEqual(set(r.body), {"intro", "empty", "proposals_empty", "skills", "proposals"})
        self.assertEqual((r.body["empty"], r.body["proposals_empty"]), ("Nog geen skills.", "Nog geen voorstellen."))
        self.assertLessEqual(len(r.body["proposals"]), 20)
        for p in r.body["proposals"]:
            self.assertRegex(p["created"], r"^(\d\d-\d\d \d\d:\d\d|-|.+)$")
        self.assertEqual(r.headers.get("Cache-Control"), "no-store")

    def test_memory_has_the_three_sections_in_page_order(self):
        r = self.conforms(self.call("GET", "/api/memory"), "/api/memory", "get", 200, JSON_UTF8)
        self.assertEqual([s["kind"] for s in r.body["sections"]], ["voorkeuren", "feiten", "geschiedenis"])
        self.assertEqual(r.body["q"], "")
        self.assertEqual(r.body["abouts"][:2], ["algemeen", "box"])
        history = r.body["sections"][2]
        self.assertLessEqual(len(history["entries"]), 30)
        self.assertEqual(history["truncated"], len(history["entries"]) < history["count"])
        added = [e["added"] for e in history["entries"]]
        self.assertEqual(added, sorted(added, reverse=True))  # newest first

    def test_a_query_filters_on_every_word_and_is_cut_to_200(self):
        word = "zzqq-geen-treffer-" + "x" * 300
        r = self.conforms(self.call("GET", "/api/memory?q=" + word), "/api/memory", "get", 200, JSON_UTF8)
        self.assertEqual(r.body["q"], word[:200])
        self.assertTrue(all(s["count"] == 0 and s["entries"] == [] and not s["truncated"] for s in r.body["sections"]))
        r = self.call("GET", "/api/memory?q=%20")  # a query of spaces is a query: no history cut, but every word matches
        self.assertEqual(r.body["q"], " ")
        self.assertFalse(r.body["sections"][2]["truncated"])

    def test_an_entry_is_what_the_list_shows_plus_branch_and_repo(self):
        listed = [e for s in self.call("GET", "/api/memory").body["sections"] for e in s["entries"]]
        if not listed:
            self.skipTest("no memory entries on this server")
        entry = listed[0]
        r = self.conforms(self.call("GET", f"/api/memory/e/{entry['id']}"), "/api/memory/e/{id}", "get", 200, JSON_UTF8)
        self.assertEqual({k: v for k, v in r.body.items() if k not in ("branch", "data_repo")}, entry)
        self.assertEqual(r.body["branch"], "memory")

    def test_an_unknown_entry_is_a_404_with_a_fixed_body(self):
        for path in ("/api/memory/e/voorkeuren/algemeen/bestaat-niet", "/api/memory/e/zomaar", "/api/memory/e/..%2f..%2fetc"):
            r = self.call("GET", path)
            if r.status == 400:  # the facade refuses a path that climbs out of its prefix before the route is reached
                continue
            self.assertEqual((r.status, r.ctype.replace(" ", ""), r.body),
                             (404, JSON_UTF8.replace(" ", ""), {"error": "No such memory entry."}), path)

    def test_other_paths_under_the_prefixes_are_not_found(self):
        for path in ("/api/memory/", "/api/memory/other", "/api/memory/e/", "/api/skills/x"):
            r = self.call("GET", path)
            self.assertEqual((r.status, r.ctype.replace(" ", ""), r.body), (404, JSON_UTF8.replace(" ", ""), {"error": "Not found."}), path)


# =====================================================================================================================
class Spec(unittest.TestCase):
    """The checks above are only as strong as the schema check: prove it rejects a wrong body."""

    def test_the_schema_check_rejects_a_wrong_shape(self):
        if SPEC is None:
            self.skipTest("PyYAML is not installed")
        state = {"$ref": "#/components/schemas/ChatState"}
        self.assertEqual(violations(state, {"discord": True, "discord_approvals": False}), [])
        self.assertTrue(violations(state, {"discord": True}))
        self.assertTrue(violations(state, {"discord": "yes", "discord_approvals": False}))
        self.assertTrue(violations({"$ref": "#/components/schemas/KittEntry"},
                                   {"id": 1, "at": "x", "author": "a", "client": "alien", "kind": "task", "text": "t"}))


if __name__ == "__main__":
    unittest.main()
