"""The logs of the LLM router and helper in PostgreSQL (HL-18): the rights of the roles, a database that is down, and
the numbered SQL files. Run: python3 -m unittest discover -s tests"""
import json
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
import log_db
import request_log
import router

ROOT = Path(__file__).resolve().parent.parent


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
