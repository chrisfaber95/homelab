"""The logs of the LLM router and helper in PostgreSQL (HL-18): the rights of the roles, a database that is down, the
import of the old SQLite files and the numbered SQL files. Run: python3 -m unittest discover -s tests"""
import json
import sqlite3
import subprocess
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path

import llm_box
import shared_postgres
import test_llm_router as base  # sets the environment before the router and the helper are imported

import psycopg2

import helper
import import_sqlite
import log_db
import request_log
import router

ROOT = Path(__file__).resolve().parent.parent
OLD_REQUESTS = """CREATE TABLE requests (id TEXT, ts TEXT NOT NULL, caller TEXT NOT NULL, tier TEXT NOT NULL,
    backend TEXT NOT NULL, escalated_from TEXT, outcome TEXT NOT NULL, duration_ms INTEGER NOT NULL, error TEXT,
    prompt_tokens INTEGER, completion_tokens INTEGER)"""
OLD_FEEDBACK = """CREATE TABLE feedback (ts TEXT NOT NULL, request_id TEXT NOT NULL UNIQUE, caller TEXT NOT NULL,
    tier TEXT NOT NULL, backend TEXT NOT NULL, note TEXT)"""
OLD_CALLS = """CREATE TABLE calls (ts TEXT NOT NULL, caller TEXT NOT NULL, device TEXT NOT NULL, job TEXT NOT NULL,
    model TEXT NOT NULL, duration_ms INTEGER NOT NULL, ok INTEGER NOT NULL, error TEXT, prompt_tokens INTEGER,
    completion_tokens INTEGER, gpu_pct INTEGER)"""


class Rights(base.RouterCase):
    def refused(self, role, statement):
        with self.assertRaises(psycopg2.errors.InsufficientPrivilege, msg=statement):
            conn = psycopg2.connect(llm_box.dsn(role))
            try:
                with conn, conn.cursor() as cursor:
                    cursor.execute(statement)
            finally:
                conn.close()

    def test_a_service_cannot_change_or_delete_a_log_row(self):
        result = router.route(base.req())
        router.add_feedback(result["request_id"])
        for role, table in (("llm_router", "requests"), ("llm_router", "feedback"), ("llm_helper", "calls")):
            for statement in (f"UPDATE {table} SET caller = 'x'", f"DELETE FROM {table}", f"TRUNCATE {table} CASCADE",
                              f"DROP TABLE {table}"):
                with self.subTest(role=role, statement=statement):
                    self.refused(role, statement)
        self.assertEqual(len(base.rows()), self.start + 1)

    def test_a_service_does_not_reach_the_log_of_the_other_or_the_import_notes(self):
        for role, table in (("llm_router", "calls"), ("llm_helper", "requests"), ("llm_router", "sqlite_imports")):
            with self.subTest(role=role, table=table):
                self.refused(role, f"SELECT * FROM {table}")


class DatabaseDown(base.RouterCase):
    def setUp(self):
        super().setUp()
        self.addCleanup(setattr, router, "LOG", router.LOG)
        router.LOG = request_log.RequestLog(log_db.LogDatabase(llm_box.CLOSED))
        from http.server import ThreadingHTTPServer
        server = ThreadingHTTPServer(("127.0.0.1", 0), router.Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        self.url = f"http://127.0.0.1:{server.server_address[1]}"

    def get(self, path):
        try:
            with urllib.request.urlopen(self.url + path) as response:
                return response.status, json.load(response)
        except urllib.error.HTTPError as e:
            with e:
                return e.code, json.load(e)

    def test_the_router_answers_and_reports_that_it_could_not_log(self):
        self.assertEqual(self.get("/health")[1]["log"]["lost"], 0)
        self.assertEqual(router.route(base.req())["output"], "from local")
        status, health = self.get("/health")
        self.assertEqual((status, health["ok"]), (200, True))
        self.assertEqual((health["log"]["ok"], health["log"]["lost"]), (False, 1))
        self.assertIn("/nonexistent", health["log"]["error"])
        self.assertEqual(self.new_rows(), [])

    def test_the_usage_view_says_that_the_log_cannot_be_read(self):
        for path in ("/v1/usage", "/usage"):
            status, body = self.get(path)
            self.assertEqual((status, body["error"]["code"]), (503, "log_unavailable"))


class Writing(base.RouterCase):
    def test_text_that_postgresql_cannot_store_is_cleaned(self):
        self.local.error = RuntimeError("half \ud83d and nul \0 end")
        with self.assertRaises(router.RouterError):
            router.route(base.req())
        self.assertIn("half ? and nul  end", self.new_rows()[0]["error"])

    def test_the_helper_logs_a_call_and_adds_it_up(self):
        for job, ok, gpu in (("summarize", True, 100), ("summarize", False, None), ("extract", True, 40)):
            helper.LOG.add(caller="llm", device="box", job=job, model="m", duration_ms=1500, ok=ok, gpu_pct=gpu)
        totals = helper.LOG.totals(7)
        self.assertEqual(totals["total"], {"count": 3, "avg_seconds": 1.5, "failures": 1})
        self.assertEqual(totals["by_job"][0], {"job": "summarize", "count": 2, "avg_seconds": 1.5, "failures": 1})
        self.assertEqual(totals["min_gpu_pct"], {"m": 40})
        self.assertEqual([(h["count"], h["failures"]) for h in helper.LOG.hourly(1)["hours"]], [(3, 1)])
        json.dumps(totals)  # no Decimal or datetime in it

    def test_a_health_check_of_the_helper_says_whether_it_can_log(self):
        self.assertEqual(helper.LOG.state(), {"ok": True, "lost": 0, "error": None})


class Import(unittest.TestCase):
    def setUp(self):
        base.fresh_logs()
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.router, self.helper = Path(folder.name) / "router.db", Path(folder.name) / "usage.db"
        now = log_db.stamp(log_db.since(0))
        self.write(self.router, [OLD_REQUESTS, OLD_FEEDBACK], [
            ("requests", (None, now, "a", "easy", "local", None, "ok", 1200, None, 5, 6)),
            ("requests", ("id1", now, "b", "hard", "claude", "local", "escalated", 900, "local: x", None, None)),
            ("requests", ("id2", now, "a", "easy", "local", None, "failed", 30, "nul \0 here", None, None)),
            ("feedback", (now, "id1", "b", "hard", "claude", "wrong"))])
        self.write(self.helper, [OLD_CALLS], [
            ("calls", (now, "llm", "box", "summarize", "m", 1000, 1, None, 1, 2, 16)),
            ("calls", (now, "llm", "box", "extract", "m", 2500, 0, "timeout: x", None, None, None))])

    @staticmethod
    def write(path, tables, new_rows):
        conn = sqlite3.connect(path)
        for table in tables:
            conn.execute(table)
        for table, row in new_rows:
            conn.execute(f"INSERT INTO {table} VALUES ({', '.join('?' * len(row))})", row)
        conn.commit()
        conn.close()

    def run_import(self):
        return import_sqlite.run(llm_box.dsn("postgres"), self.router, self.helper)

    def test_every_row_arrives_and_the_counts_match(self):
        self.assertEqual(self.run_import(), {"requests": (3, 3), "feedback": (1, 1), "calls": (2, 2)})
        self.assertEqual([(r["id"], r["outcome"], r["error"]) for r in base.rows()],
                         [(None, "ok", None), ("id1", "escalated", "local: x"), ("id2", "failed", "nul  here")])
        self.assertEqual([c["ok"] for c in base.rows("calls")], [True, False])

    def test_the_usage_view_shows_the_numbers_of_the_old_file(self):
        self.run_import()
        old = sqlite3.connect(self.router)
        self.addCleanup(old.close)
        expected = old.execute("""SELECT caller, tier, backend, outcome, COUNT(*), COALESCE(SUM(duration_ms), 0),
            COALESCE(SUM(prompt_tokens), 0), COALESCE(SUM(completion_tokens), 0) FROM requests
            GROUP BY caller, tier, backend, outcome""").fetchall()
        view = router.usage(7)
        self.assertEqual(sorted(tuple(g.values()) for g in view["groups"]), sorted(expected))
        self.assertEqual((view["total"], view["escalations"], view["thumbs_down"]["total"]), (3, 1, 1))
        when = old.execute("SELECT ts FROM feedback").fetchone()[0]
        self.assertEqual(view["thumbs_down"]["recent"][0]["ts"], when)  # the same text as before
        self.assertEqual(helper.LOG.totals(7)["total"], {"count": 2, "avg_seconds": 1.8, "failures": 1})

    def test_a_second_run_adds_only_what_came_after_it(self):
        self.run_import()
        router.LOG.add(id="new", caller="n", tier="easy", backend="local", outcome="ok", duration_ms=1)
        self.write(self.helper, [], [("calls", (log_db.stamp(log_db.since(0)), "late", "box", "extract", "m", 1, 1, *[None] * 4))])
        self.assertEqual(self.run_import(), {"requests": (0, 3), "feedback": (0, 1), "calls": (1, 3)})
        self.assertEqual((len(base.rows()), len(base.rows("calls"))), (4, 3))

    def test_a_log_from_before_request_ids(self):
        self.router.unlink()
        self.write(self.router, [OLD_REQUESTS.replace("id TEXT, ", ""), OLD_FEEDBACK],
                   [("requests", ("2026-01-01T00:00:00+00:00", "a", "easy", "local", None, "ok", 1, None, 1, 1))])
        self.assertEqual(self.run_import()["requests"], (1, 1))
        self.assertIsNone(base.rows()[0]["id"])

    def test_a_count_that_differs_imports_nothing(self):
        box = shared_postgres.server()
        box.sql("llm", "CREATE FUNCTION drop_row() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RETURN NULL; END'")
        box.sql("llm", "CREATE TRIGGER lose BEFORE INSERT ON calls FOR EACH ROW EXECUTE FUNCTION drop_row()")
        with self.assertRaisesRegex(import_sqlite.CountMismatch, "calls: 2 rows in SQLite, 0 in PostgreSQL"):
            self.run_import()
        self.assertEqual(base.rows(), [])  # also not the table that did match
        done = subprocess.run([sys.executable, "-I", ROOT / "llm" / "import_sqlite.py", "--dsn", llm_box.dsn("postgres"),
                               "--helper", self.helper], capture_output=True, text=True)
        self.assertEqual(done.returncode, 1)
        self.assertIn("nothing imported: calls", done.stderr)


class Migrations(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = Path(folder.name)
        box = shared_postgres.server()
        box.sql("postgres", "DROP DATABASE IF EXISTS steps")
        box.sql("postgres", "CREATE DATABASE steps")
        (self.folder / "001_one.sql").write_text("CREATE TABLE one (n int);")

    def names(self):
        return shared_postgres.server().sql("steps", "SELECT string_agg(name, ',' ORDER BY name) FROM schema_migrations")

    def test_each_file_runs_once(self):
        self.assertIn("schema: 001_one", shared_postgres.migrate("steps", self.folder).stdout)
        (self.folder / "002_two.sql").write_text("CREATE TABLE two (n int)\n;")
        self.assertEqual(shared_postgres.migrate("steps", self.folder).stdout, "schema: 002_two\n")
        self.assertEqual(shared_postgres.migrate("steps", self.folder).stdout, "")
        self.assertEqual(self.names(), "001_one,002_two")

    def test_a_file_that_changed_after_it_ran_is_an_error(self):
        shared_postgres.migrate("steps", self.folder)
        (self.folder / "001_one.sql").write_text("CREATE TABLE one (n bigint);")
        done = shared_postgres.migrate("steps", self.folder)
        self.assertNotEqual(done.returncode, 0)
        self.assertIn("add a new file", done.stderr)

    def test_a_file_that_fails_leaves_nothing_behind(self):
        (self.folder / "002_two.sql").write_text("CREATE TABLE two (n int); SELECT broken;")
        self.assertNotEqual(shared_postgres.migrate("steps", self.folder).returncode, 0)
        self.assertEqual(self.names(), "001_one")
        self.assertEqual(shared_postgres.server().sql("steps", "SELECT to_regclass('two')"), "")


if __name__ == "__main__":
    unittest.main()
