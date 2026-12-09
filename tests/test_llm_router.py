"""LLM router (H-012): tier table, fail/escalate, append-only log, claude CLI backend, HTTP endpoint, F-017 shim.
Fake backends only: no Ollama, no claude, no network beyond loopback.
Run: python3 -m unittest discover -s tests"""
import json
import os
import sqlite3
import stat
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TMP = Path(tempfile.mkdtemp())
os.environ.update(ROUTER_DB=str(TMP / "router.db"), LLM_DB=str(TMP / "usage.db"), ROUTER_CONFIG=str(TMP / "router.json"))
sys.path.insert(0, str(ROOT / "llm"))
import helper  # noqa: E402
import jobs  # noqa: E402
import netutil  # noqa: E402
import router  # noqa: E402

TABLE = {"tiers": {
    "easy": {"backend": "local", "timeout": 5, "on_failure": "fail"},
    "easy-esc": {"backend": "local", "timeout": 5, "on_failure": "escalate"},
    "hard": {"backend": "claude", "timeout": 5, "on_failure": "fail"},
    "hard-esc": {"backend": "claude", "timeout": 5, "on_failure": "escalate"},
}}


def write_table(table):
    (TMP / "router.json").write_text(json.dumps(table))


def rows(where="1"):
    conn = sqlite3.connect(os.environ["ROUTER_DB"])
    conn.row_factory = sqlite3.Row
    return [dict(r) for r in conn.execute(f"SELECT * FROM requests WHERE {where} ORDER BY rowid")]


class Fake:
    """A fake backend: returns text, or raises the given JobError; remembers its calls."""

    def __init__(self, text="answer", error=None, tokens=(3, 4)):
        self.text, self.error, self.tokens, self.calls = text, error, tokens, []

    def __call__(self, req, timeout):
        self.calls.append((req, timeout))
        if self.error:
            raise self.error
        return (self.text, *self.tokens)


def req(**kw):
    return {"caller": "test", "tier": "easy", "prompt": "hi"} | kw


class RouterCase(unittest.TestCase):
    def setUp(self):
        write_table(TABLE)
        router.db().close()
        self.saved = dict(router.BACKENDS)
        self.local, self.claude = Fake("from local"), Fake("from claude", tokens=(10, 20))
        router.BACKENDS.update(local=self.local, claude=self.claude)
        self.start = len(rows())

    def tearDown(self):
        router.BACKENDS.update(self.saved)

    def new_rows(self):
        return rows()[self.start:]


class Routing(RouterCase):
    def test_tier_picks_backend_and_logs(self):
        r = router.route(req(caller="job-a", tier="easy"))
        self.assertEqual((r["output"], r["backend"], r["outcome"]), ("from local", "local", "ok"))
        r = router.route(req(caller="job-b", tier="hard"))
        self.assertEqual((r["output"], r["backend"]), ("from claude", "claude"))
        a, b = self.new_rows()
        self.assertEqual((a["caller"], a["tier"], a["backend"], a["outcome"], a["prompt_tokens"]),
                         ("job-a", "easy", "local", "ok", 3))
        self.assertEqual((b["caller"], b["tier"], b["backend"], b["prompt_tokens"], b["completion_tokens"]),
                         ("job-b", "hard", "claude", 10, 20))
        self.assertIsNotNone(a["duration_ms"])

    def test_changing_the_table_changes_routing_without_restart(self):
        router.route(req(tier="easy"))
        self.assertEqual(len(self.local.calls), 1)
        write_table({"tiers": {"easy": {"backend": "claude", "timeout": 5}}})
        os.utime(TMP / "router.json", ns=(10**18, 10**18 + 1))  # force a new mtime
        router.route(req(tier="easy"))
        self.assertEqual(len(self.claude.calls), 1)
        write_table({"tiers": {"brand-new": {"backend": "local", "timeout": 5}}})
        os.utime(TMP / "router.json", ns=(10**18, 10**18 + 2))
        self.assertEqual(router.route(req(tier="brand-new"))["backend"], "local")

    def test_bad_requests_are_rejected_and_not_logged(self):
        for bad, code in [(req(caller=""), "bad_request"), ({"tier": "easy", "prompt": "x"}, "bad_request"),
                          (req(tier=None), "bad_request"), (req(tier="nope"), "unknown_tier"),
                          (req(prompt=" "), "bad_request"), (req(job="poem"), "bad_request"),
                          (req(timeout=99999), "bad_request"), ("text", "bad_request")]:
            with self.subTest(bad=bad), self.assertRaises(router.RouterError) as cm:
                router.route(bad)
            self.assertEqual(cm.exception.code, code)
        self.assertEqual(self.new_rows(), [])

    def test_broken_table_is_a_visible_error(self):
        write_table({"tiers": {"easy": {"backend": "gpt", "timeout": 5}}})
        os.utime(TMP / "router.json", ns=(10**18, 10**18 + 3))
        with self.assertRaises(router.RouterError) as cm:
            router.route(req())
        self.assertEqual(cm.exception.code, "bad_config")


class Failure(RouterCase):
    def test_fail_tier_returns_the_error_and_logs_failed(self):
        self.local.error = jobs.JobError(504, "too slow", "timeout")
        with self.assertRaises(router.RouterError) as cm:
            router.route(req(tier="easy"))
        self.assertEqual((cm.exception.status, cm.exception.code), (504, "timeout"))
        self.assertEqual(self.claude.calls, [])
        (row,) = self.new_rows()
        self.assertEqual((row["outcome"], row["backend"], row["escalated_from"]), ("failed", "local", None))

    def test_escalate_tries_the_other_backend_and_logs_it(self):
        self.local.error = jobs.JobError(504, "too slow", "timeout")
        r = router.route(req(tier="easy-esc"))
        self.assertEqual((r["output"], r["backend"], r["outcome"], r["escalated_from"]),
                         ("from claude", "claude", "escalated", "local"))
        (row,) = self.new_rows()
        self.assertEqual((row["outcome"], row["backend"], row["escalated_from"]), ("escalated", "claude", "local"))
        self.assertIn("timeout", row["error"])
        self.assertEqual(row["completion_tokens"], 20)

    def test_escalation_works_from_claude_to_local_too(self):
        self.claude.error = jobs.JobError(502, "cli broke", "claude_error")
        r = router.route(req(tier="hard-esc"))
        self.assertEqual((r["backend"], r["outcome"], r["escalated_from"]), ("local", "escalated", "claude"))

    def test_escalation_that_also_fails_is_failed_with_both_errors(self):
        self.local.error = jobs.JobError(503, "down", "ollama_unreachable")
        self.claude.error = jobs.JobError(502, "cli broke", "claude_error")
        with self.assertRaises(router.RouterError) as cm:
            router.route(req(tier="easy-esc"))
        self.assertIn("ollama_unreachable", str(cm.exception))
        self.assertIn("claude_error", str(cm.exception))
        (row,) = self.new_rows()
        self.assertEqual((row["outcome"], row["backend"], row["escalated_from"]), ("failed", "claude", "local"))

    def test_backend_bug_is_a_logged_failure(self):
        self.local.error = RuntimeError("boom")
        with self.assertRaises(router.RouterError) as cm:
            router.route(req())
        self.assertEqual(cm.exception.status, 500)
        self.assertEqual(self.new_rows()[0]["outcome"], "failed")

    def test_bad_request_from_a_backend_does_not_escalate(self):
        self.local.error = jobs.JobError(400, "no fields", "bad_request")
        with self.assertRaises(router.RouterError):
            router.route(req(tier="easy-esc"))
        self.assertEqual(self.claude.calls, [])


class Log(RouterCase):
    def test_log_is_append_only(self):
        router.route(req())
        conn = sqlite3.connect(os.environ["ROUTER_DB"])
        for sql in ("UPDATE requests SET caller = 'x'", "DELETE FROM requests"):
            with self.subTest(sql=sql), self.assertRaises(sqlite3.DatabaseError):
                conn.execute(sql)
        conn.close()

    def test_usage_view(self):
        self.local.tokens = (None, None)  # a backend that reports no tokens: stored as NULL
        router.route(req(caller="u-a", tier="easy"))
        router.route(req(caller="u-a", tier="hard"))
        u = router.usage(1)
        mine = [g for g in u["groups"] if g["caller"] == "u-a"]
        self.assertEqual({(g["tier"], g["backend"]) for g in mine}, {("easy", "local"), ("hard", "claude")})
        self.assertGreaterEqual(u["claude_runs_avoided"], 1)
        self.assertEqual(self.new_rows()[0]["prompt_tokens"], None)


class Feedback(RouterCase):
    def test_every_response_has_a_request_id_and_the_log_stores_it(self):
        r = router.route(req(caller="fb-a", tier="hard"))
        self.assertEqual(self.new_rows()[0]["id"], r["request_id"])
        self.assertNotEqual(router.route(req())["request_id"], r["request_id"])
        self.local.error = jobs.JobError(504, "slow", "timeout")
        with self.assertRaises(router.RouterError) as cm:
            router.route(req())
        self.assertEqual(self.new_rows()[-1]["id"], cm.exception.request_id)
        with self.assertRaises(router.RouterError) as cm:
            router.route({"tier": "easy"})  # bad request: not logged, still has an id
        self.assertTrue(cm.exception.request_id)

    def test_thumbs_down_is_stored_with_caller_tier_backend_and_shows_in_usage(self):
        r = router.route(req(caller="fb-b", tier="hard"))
        f = router.add_feedback(r["request_id"], "wrong date")
        self.assertEqual((f["caller"], f["tier"], f["backend"], f["note"]), ("fb-b", "hard", "claude", "wrong date"))
        self.assertEqual(router.add_feedback(r["request_id"])["note"], "wrong date")  # idempotent
        td = router.usage(1)["thumbs_down"]
        self.assertEqual([(g["caller"], g["tier"], g["backend"], g["count"]) for g in td["groups"]
                          if g["caller"] == "fb-b"], [("fb-b", "hard", "claude", 1)])
        self.assertIn(r["request_id"], [x["request_id"] for x in td["recent"]])

    def test_feedback_uses_the_backend_that_answered_after_an_escalation(self):
        self.local.error = jobs.JobError(502, "down", "ollama_unreachable")
        r = router.route(req(caller="fb-c", tier="easy-esc"))
        self.assertEqual(router.add_feedback(r["request_id"])["backend"], "claude")

    def test_feedback_errors(self):
        for rid, code in [("nope", "unknown_request"), ("", "bad_request"), (None, "bad_request")]:
            with self.subTest(rid=rid), self.assertRaises(router.RouterError) as cm:
                router.add_feedback(rid)
            self.assertEqual(cm.exception.code, code)
        self.local.error = jobs.JobError(504, "slow", "timeout")
        with self.assertRaises(router.RouterError) as cm:
            router.route(req(caller="fb-d"))
        with self.assertRaises(router.RouterError) as cm2:
            router.add_feedback(cm.exception.request_id)
        self.assertEqual(cm2.exception.code, "no_answer")

    def test_old_log_without_ids_is_migrated(self):
        old = TMP / "old.db"
        conn = sqlite3.connect(old)
        conn.execute("""CREATE TABLE requests (ts TEXT NOT NULL, caller TEXT NOT NULL, tier TEXT NOT NULL,
            backend TEXT NOT NULL, escalated_from TEXT, outcome TEXT NOT NULL, duration_ms INTEGER NOT NULL,
            error TEXT, prompt_tokens INTEGER, completion_tokens INTEGER)""")
        conn.execute("INSERT INTO requests VALUES ('2026-01-01T00:00:00+00:00','a','easy','local',NULL,'ok',1,NULL,1,1)")
        conn.commit()
        conn.close()
        saved = os.environ["ROUTER_DB"]
        os.environ["ROUTER_DB"] = str(old)
        try:
            router.db().close()
            conn = sqlite3.connect(old)
            self.assertEqual(conn.execute("SELECT id FROM requests").fetchall(), [(None,)])
            conn.close()
            router.route(req())  # new rows get ids
        finally:
            os.environ["ROUTER_DB"] = saved


class Avoided(RouterCase):
    def fresh(self, table):
        write_table(table)
        saved = os.environ["ROUTER_DB"]
        os.environ["ROUTER_DB"] = str(TMP / f"avoided-{len(os.listdir(TMP))}.db")
        self.addCleanup(os.environ.__setitem__, "ROUTER_DB", saved)

    def test_counts_local_answers_where_the_baseline_is_claude(self):
        self.fresh({"tiers": {"easy": {"backend": "local", "timeout": 5}, "hard": {"backend": "claude", "timeout": 5},
                              "loc": {"backend": "local", "timeout": 5, "baseline": "local"},
                              "esc": {"backend": "claude", "timeout": 5, "on_failure": "escalate"}}})
        router.route(req(tier="easy"))
        router.route(req(tier="easy"))
        router.route(req(tier="loc"))  # always local anyway: nothing avoided
        router.route(req(tier="hard"))
        self.claude.error = jobs.JobError(502, "x", "claude_error")
        router.route(req(tier="esc"))  # claude failed, local answered: claude was tried, not avoided
        u = router.usage(1)
        self.assertEqual((u["total"], u["served_locally"], u["claude_runs_avoided"], u["escalations"]), (5, 4, 2, 1))
        self.assertEqual(u["share_local"], 0.8)

    def test_default_backend_local_means_nothing_is_avoided(self):
        self.fresh({"default_backend": "local", "tiers": {"easy": {"backend": "local", "timeout": 5}}})
        router.route(req())
        self.assertEqual(router.usage(1)["claude_runs_avoided"], 0)

    def test_per_caller_and_tier_totals(self):
        self.fresh(TABLE)
        for tier in ("easy", "easy", "hard"):
            router.route(req(caller="pc", tier=tier))
        self.local.error = jobs.JobError(504, "slow", "timeout")
        with self.assertRaises(router.RouterError):
            router.route(req(caller="pc", tier="easy"))
        got = {(p["tier"]): p for p in router.usage(1)["by_caller_tier"] if p["caller"] == "pc"}
        self.assertEqual((got["easy"]["count"], got["easy"]["local"], got["easy"]["failed"]), (3, 2, 1))
        self.assertEqual((got["hard"]["count"], got["hard"]["claude"]), (1, 1))

    def test_bad_default_backend_is_refused(self):
        write_table({"default_backend": "gpt", "tiers": {"easy": {"backend": "local", "timeout": 5}}})
        with self.assertRaises(ValueError):
            router.load_tiers()


class ClaudeCli(RouterCase):
    """The real run_claude against a fake `claude` script."""

    def setUp(self):
        super().setUp()
        router.BACKENDS["claude"] = self.saved["claude"]
        self.bin = TMP / "fake-claude"
        self.args_file = TMP / "args.txt"
        self.set_script('echo "$@" > "$ARGS"; cat > "$ARGS.stdin"; echo "key=${ANTHROPIC_API_KEY-unset}" >> "$ARGS"; '
                        'echo \'{"type":"result","is_error":false,"result":"cli answer","usage":{"input_tokens":5,'
                        '"cache_read_input_tokens":100,"output_tokens":7}}\'')

    def set_script(self, body):
        self.bin.write_text(f"#!/bin/sh\n{body}\n")
        self.bin.chmod(self.bin.stat().st_mode | stat.S_IXUSR)
        os.environ["ARGS"] = str(self.args_file)
        write_table(TABLE | {"claude": {"command": str(self.bin), "model": "sonnet"}})
        os.utime(TMP / "router.json", ns=(2 * 10**18 + len(body), 2 * 10**18 + len(body)))

    def reply(self, obj):
        (TMP / "reply.json").write_text(json.dumps(obj))
        self.set_script(f'cat >/dev/null; cat "{TMP / "reply.json"}"')

    def test_json_output_gives_text_and_tokens_and_no_api_key(self):
        os.environ["ANTHROPIC_API_KEY"] = "sk-must-not-leak"
        try:
            r = router.route(req(tier="hard", prompt="question?", system="be brief"))
        finally:
            del os.environ["ANTHROPIC_API_KEY"]
        self.assertEqual((r["output"], r["backend"]), ("cli answer", "claude"))
        self.assertEqual(r["usage"], {"prompt_tokens": 105, "completion_tokens": 7})
        args = self.args_file.read_text()
        self.assertIn("-p --output-format json --tools  --model sonnet", args)
        self.assertIn("key=unset", args)
        self.assertEqual(Path(str(self.args_file) + ".stdin").read_text(), "be brief\n\nquestion?")
        self.assertEqual(self.new_rows()[0]["prompt_tokens"], 105)

    def test_missing_token_counts_are_left_empty(self):
        self.set_script('cat >/dev/null; echo \'{"result":"no usage here","is_error":false}\'')
        router.route(req(tier="hard"))
        row = self.new_rows()[0]
        self.assertEqual((row["outcome"], row["prompt_tokens"], row["completion_tokens"]), ("ok", None, None))

    def test_cli_errors_and_timeouts_fail_visibly(self):
        for script, code in [('cat >/dev/null; echo oops >&2; exit 3', "claude_error"),
                             ('cat >/dev/null; echo \'{"is_error":true,"result":"rate limited"}\'', "claude_error"),
                             ('cat >/dev/null; echo not-json', "claude_error"),
                             ('cat >/dev/null; exec sleep 5', "timeout")]:
            self.set_script(script)
            with self.subTest(script=script), self.assertRaises(router.RouterError) as cm:
                router.route(req(tier="hard", timeout=1))
            self.assertEqual(cm.exception.code, code)
        self.assertTrue(all(r["outcome"] == "failed" for r in self.new_rows()))

    def test_missing_cli_is_unavailable(self):
        write_table(TABLE | {"claude": {"command": str(TMP / "does-not-exist")}})
        os.utime(TMP / "router.json", ns=(3 * 10**18, 3 * 10**18))
        with self.assertRaises(router.RouterError) as cm:
            router.route(req(tier="hard"))
        self.assertEqual(cm.exception.code, "claude_unavailable")

    def test_extract_job_on_claude_is_validated(self):
        self.reply({"result": "```json\n{\"name\": \"Ann\"}\n```", "is_error": False})
        r = router.route(req(tier="hard", job="extract", fields=["name"]))
        self.assertEqual(json.loads(r["output"]), {"name": "Ann"})
        self.reply({"result": '{"other": 1}', "is_error": False})
        with self.assertRaises(router.RouterError) as cm:
            router.route(req(tier="hard", job="extract", fields=["name"]))
        self.assertEqual(cm.exception.code, "invalid_output")


class UsageLimit(RouterCase):
    """H-036: the router learns that Chris's own Claude usage limit is reached, and when it resets."""

    def setUp(self):
        super().setUp()
        router.clear_limit()
        router.BACKENDS["claude"] = self.saved["claude"]
        self.bin = TMP / "fake-claude-limit"
        write_table(TABLE | {"claude": {"command": str(self.bin)}})
        os.utime(TMP / "router.json", ns=(5 * 10**18 + id(self) % 10**9, 5 * 10**18 + id(self) % 10**9))

    def script(self, body):
        self.bin.write_text(f"#!/bin/sh\ncat >/dev/null\n{body}\n")
        self.bin.chmod(self.bin.stat().st_mode | stat.S_IXUSR)

    def test_default_is_not_reached(self):
        self.assertEqual(router.limit_status(), {"reached": False, "resets_at": None, "since": None, "source": "cli"})

    def test_epoch_message_marks_the_limit_with_its_reset(self):
        self.script("echo 'Claude AI usage limit reached|4102444800'; exit 1")
        with self.assertRaises(router.RouterError) as cm:
            router.route(req(tier="hard"))
        self.assertEqual((cm.exception.status, cm.exception.code), (429, "claude_limit"))
        st = router.limit_status()
        self.assertTrue(st["reached"])
        self.assertEqual(st["resets_at"], "2100-01-01T00:00:00+00:00")

    def test_json_error_and_rejected_rate_limit_event(self):
        self.script('echo \'{"type":"result","is_error":true,"result":"You\\u0027ve hit your limit"}\'')
        with self.assertRaises(router.RouterError):
            router.route(req(tier="hard"))
        self.assertTrue(router.limit_status()["reached"])  # reset unknown: held for the default hour
        router.clear_limit()
        self.script('echo \'[{"type":"rate_limit_event","rate_limit_info":{"status":"rejected","resetsAt":4102444800}},'
                    '{"type":"result","is_error":true,"result":"nope"}]\'')
        with self.assertRaises(router.RouterError):
            router.route(req(tier="hard"))
        self.assertEqual(router.limit_status()["resets_at"], "2100-01-01T00:00:00+00:00")

    def test_clock_time_reset_in_a_named_zone(self):
        now = router.datetime(2026, 12, 9, 10, 0, tzinfo=router.timezone.utc)  # 11:00 in Amsterdam
        reached, at = router.parse_limit("You've hit your limit · resets 3pm (Europe/Amsterdam)", now)
        self.assertEqual((reached, at), (True, router.datetime(2026, 12, 9, 14, 0, tzinfo=router.timezone.utc)))
        reached, at = router.parse_limit("You've hit your limit · resets 9am (Europe/Amsterdam)", now)
        self.assertEqual(at, router.datetime(2026, 12, 10, 8, 0, tzinfo=router.timezone.utc))

    def test_other_errors_and_answers_are_not_a_limit(self):
        for body in ['echo oops >&2; exit 3', 'echo \'{"is_error":true,"result":"rate limited"}\'',
                     'echo \'{"is_error":false,"result":"a usage limit reached essay"}\'']:
            self.script(body)
            with self.subTest(body=body):
                try:
                    router.route(req(tier="hard"))
                except router.RouterError:
                    pass
                self.assertFalse(router.limit_status()["reached"])

    def test_mark_ends_at_reset_hold_or_next_answer(self):
        now = router.datetime.now(router.timezone.utc)
        router.note_limit("usage limit reached|%d" % (now.timestamp() + 600), now)
        self.assertTrue(router.limit_status(now)["reached"])
        self.assertFalse(router.limit_status(now + router.timedelta(minutes=11))["reached"])
        router.note_limit("You've hit your limit", now)  # unknown reset: the hold
        self.assertTrue(router.limit_status(now + router.timedelta(minutes=59))["reached"])
        self.assertFalse(router.limit_status(now + router.timedelta(minutes=61))["reached"])
        router.note_limit("You've hit your limit", now)
        self.script('echo \'{"result":"back","is_error":false}\'')
        router.route(req(tier="hard"))
        self.assertFalse(router.limit_status()["reached"])

    def test_check_probes_at_most_once_per_interval_and_never_with_an_api_key(self):
        os.environ["ANTHROPIC_API_KEY"] = "sk-must-not-leak"
        self.script('echo "key=${ANTHROPIC_API_KEY-unset}" >> "$ARGS.probe"; echo \'usage limit reached|4102444800\'; exit 1')
        os.environ["ARGS"] = str(TMP / "limit-args")
        router._last_probe["at"] = 0.0
        try:
            self.assertTrue(router.check_limit()["reached"])
            router.check_limit()
        finally:
            del os.environ["ANTHROPIC_API_KEY"]
        self.assertEqual((TMP / "limit-args.probe").read_text(), "key=unset\n")

    def test_http_status(self):
        from http.server import ThreadingHTTPServer
        server = ThreadingHTTPServer(("127.0.0.1", 0), router.Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            router.note_limit("usage limit reached|4102444800")
            with urllib.request.urlopen(f"http://127.0.0.1:{server.server_address[1]}/v1/limit") as resp:
                body = json.load(resp)
        finally:
            server.shutdown()
            server.server_close()
        self.assertEqual((body["reached"], body["resets_at"]), (True, "2100-01-01T00:00:00+00:00"))


class LocalBackend(RouterCase):
    """The real run_local on the F-017 core, with a fake Ollama."""

    def setUp(self):
        super().setUp()
        router.BACKENDS["local"] = self.saved["local"]
        self.sent = []
        self.reply = {"message": {"content": '{"name": "Ann"}'}, "prompt_eval_count": 8, "eval_count": 3}
        self._ollama, jobs.ollama = jobs.ollama, lambda path, body=None, timeout=10: (self.sent.append(body), self.reply)[1]

    def tearDown(self):
        jobs.ollama = self._ollama
        super().tearDown()

    def test_summarize_job_uses_the_f017_prompt_and_reports_tokens(self):
        self.reply = {"message": {"content": "short"}, "prompt_eval_count": 8, "eval_count": 3}
        r = router.route(req(job="summarize", prompt="long text"))
        self.assertEqual((r["output"], r["usage"]), ("short", {"prompt_tokens": 8, "completion_tokens": 3}))
        self.assertEqual(self.sent[0]["messages"][0]["content"], jobs.SUMMARIZE_PROMPT)

    def test_extract_job_is_validated_and_plain_chat_works(self):
        r = router.route(req(job="extract", fields=["name"]))
        self.assertEqual(json.loads(r["output"]), {"name": "Ann"})
        self.reply = {"message": {"content": "hello"}}
        r = router.route(req(system="sys"))
        self.assertEqual((r["output"], r["usage"]["prompt_tokens"]), ("hello", None))
        self.assertEqual(self.sent[-1]["messages"][0], {"role": "system", "content": "sys"})

    def test_too_long_text_escalates_when_the_tier_says_so(self):
        r = router.route(req(tier="easy-esc", job="summarize", prompt="x" * 50000))
        self.assertEqual((r["backend"], r["outcome"]), ("claude", "escalated"))


class Http(RouterCase):
    @classmethod
    def setUpClass(cls):
        from http.server import ThreadingHTTPServer
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), router.Handler)
        cls.url = f"http://127.0.0.1:{cls.server.server_address[1]}"
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()

    def post(self, body, path="/v1/route"):
        r = urllib.request.Request(self.url + path, data=json.dumps(body).encode(), method="POST")
        try:
            with urllib.request.urlopen(r) as resp:
                return resp.status, json.load(resp)
        except urllib.error.HTTPError as e:
            return e.code, json.load(e)

    def test_route_ok_and_errors(self):
        status, body = self.post(req(tier="hard"))
        self.assertEqual((status, body["output"], body["backend"]), (200, "from claude", "claude"))
        status, body = self.post({"tier": "easy", "prompt": "x"})
        self.assertEqual((status, body["error"]["code"]), (400, "bad_request"))
        self.local.error = jobs.JobError(504, "slow", "timeout")
        status, body = self.post(req(tier="easy"))
        self.assertEqual((status, body["error"]["code"]), (504, "timeout"))
        self.assertEqual(self.post({}, "/nope")[0], 404)

    def test_tiers_usage_health(self):
        for path, key in [("/v1/tiers", "tiers"), ("/v1/usage?days=1", "groups"), ("/health", "ok")]:
            with urllib.request.urlopen(self.url + path) as resp:
                self.assertIn(key, json.load(resp))

    def test_request_id_and_feedback_over_http(self):
        status, body = self.post(req(caller="http-fb", tier="hard"))
        self.assertTrue(body["request_id"])
        status, fb = self.post({"request_id": body["request_id"], "note": "meh"}, "/v1/feedback")
        self.assertEqual((status, fb["caller"], fb["tier"], fb["backend"]), (200, "http-fb", "hard", "claude"))
        self.assertEqual(self.post({"request_id": "zzz"}, "/v1/feedback")[0], 404)
        self.assertEqual(self.post([], "/v1/feedback")[0], 400)
        status, err = self.post({"tier": "easy", "prompt": "x"})
        self.assertTrue(err["error"]["request_id"])
        self.local.error = jobs.JobError(504, "slow", "timeout")
        r = urllib.request.Request(self.url + "/v1/route", data=json.dumps(req()).encode(), method="POST")
        with self.assertRaises(urllib.error.HTTPError) as cm:
            urllib.request.urlopen(r)
        self.assertTrue(cm.exception.headers["X-Request-Id"])

    def test_usage_page_shows_counts_and_thumbs_down_and_escapes(self):
        _, body = self.post(req(caller="page-caller", tier="hard"))
        self.post({"request_id": body["request_id"], "note": "<b>bad</b>"}, "/v1/feedback")
        with urllib.request.urlopen(self.url + "/usage?days=1") as resp:
            self.assertTrue(resp.headers["Content-Type"].startswith("text/html"))
            html = resp.read().decode()
        self.assertIn("Claude runs avoided", html)
        self.assertIn("&lt;b&gt;bad&lt;/b&gt;", html)
        self.assertNotIn("<b>bad</b>", html)
        self.assertIn("page-caller", html)
        self.assertIn(body["request_id"], html)

    def test_only_loopback_and_tailnet_clients(self):
        for ip, ok in [("127.0.0.1", True), ("100.85.70.34", True), ("::ffff:100.64.1.1", True),
                       ("192.168.1.20", False), ("8.8.8.8", False)]:
            self.assertEqual(netutil.client_allowed(ip), ok, ip)


class Shim(unittest.TestCase):
    """The F-017 helper forwards to the router with caller f017-legacy and tier easy."""

    @classmethod
    def setUpClass(cls):
        from http.server import ThreadingHTTPServer
        write_table(TABLE)
        cls.seen = []
        outer = cls

        class FakeRouter(router.Handler):
            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                outer.seen.append(body)
                if body["messages"][0]["content"] == "fail":
                    return self.send_error_json(504, "slow", "timeout")
                self.send_json(200, {"output": "summary", "backend": "local", "outcome": "ok",
                                     "usage": {"prompt_tokens": 2, "completion_tokens": 1}})

        cls.router = ThreadingHTTPServer(("127.0.0.1", 0), FakeRouter)
        jobs.CONF["router_port"] = cls.router.server_address[1]
        cls.helper = ThreadingHTTPServer(("127.0.0.1", 0), helper.Handler)
        for s in (cls.router, cls.helper):
            threading.Thread(target=s.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        for s in (cls.router, cls.helper):
            s.shutdown()
            s.server_close()

    def chat(self, text, headers=None):
        r = urllib.request.Request(f"http://127.0.0.1:{self.helper.server_address[1]}/v1/chat/completions",
                                   data=json.dumps({"model": "summarize", "messages": [{"role": "user", "content": text}]}).encode(),
                                   headers=headers or {}, method="POST")
        try:
            with urllib.request.urlopen(r) as resp:
                return resp.status, json.load(resp)
        except urllib.error.HTTPError as e:
            return e.code, json.load(e)

    def test_default_caller_and_tier(self):
        status, body = self.chat("some text")
        self.assertEqual(status, 200)
        self.assertEqual(body["choices"][0]["message"]["content"], "summary")
        self.assertEqual(body["usage"]["total_tokens"], 3)
        self.assertEqual((self.seen[-1]["caller"], self.seen[-1]["tier"], self.seen[-1]["job"]),
                         ("f017-legacy", "easy", "summarize"))

    def test_given_caller_is_kept_and_router_errors_keep_their_shape(self):
        self.chat("x", {"X-LLM-Caller": "old-script"})
        self.assertEqual(self.seen[-1]["caller"], "old-script")
        status, body = self.chat("fail")
        self.assertEqual((status, body["error"]["code"]), (504, "timeout"))

    def test_router_down_is_503(self):
        port = jobs.CONF["router_port"]
        jobs.CONF["router_port"] = 1
        try:
            status, body = self.chat("x")
        finally:
            jobs.CONF["router_port"] = port
        self.assertEqual((status, body["error"]["code"]), (503, "router_unreachable"))


if __name__ == "__main__":
    unittest.main()
