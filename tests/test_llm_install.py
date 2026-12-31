"""The database part of scripts/17-llm.sh (HL-18): the real functions of scripts/lib/postgres.sh and llm-db.sh against a
throwaway PostgreSQL with peer authentication. Only what needs root is pretended: other accounts, systemctl, chown.
Run: python3 -m unittest discover -s tests"""
import getpass
import os
import sqlite3
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

import test_llm_logs as logs
from throwaway_postgres import ThrowawayPostgres

ROOT = Path(__file__).resolve().parent.parent
PRETEND = f"""set -euo pipefail
source "{ROOT}/scripts/lib/postgres.sh"; source "{ROOT}/scripts/lib/old-files.sh"
source "{ROOT}/scripts/lib/llm-db.sh"
as_postgres() {{ PGUSER=postgres "$@"; }}
as_account() {{ shift; env -u PGUSER "$@"; }}
systemctl() {{ echo "systemctl $*"; }}
systemd-tmpfiles() {{ mkdir -p "$LLM_OLD_LOGS"; }}
chown() {{ :; }}
sleep() {{ command sleep 0.2; }}
LLM_ROUTER_SQLITE=$BOX/llm-router/router.db; LLM_HELPER_SQLITE=$BOX/llm-helper/usage.db
LLM_OLD_LOGS=$BOX/old; TMPFILES_DIR=$BOX
"""


class InstallCase(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.pg = ThrowawayPostgres(cls)
        # As on the box: `postgres` gets in, everybody else only as the role with the name of their own account.
        (cls.pg.root / "data/pg_hba.conf").write_text("# rules\nlocal all postgres trust\nlocal all all peer\n")
        cls.pg.sql("postgres", "SELECT pg_reload_conf()")
        time.sleep(0.3)
        folder = tempfile.TemporaryDirectory()
        cls.addClassCleanup(folder.cleanup)
        cls.box = Path(folder.name)
        cls.done = cls.bash(f"""for role in llm_router llm_helper; do pg_role $role; done
pg_database llm postgres "TEMPLATE template0 ENCODING 'UTF8' LOCALE 'C.UTF-8'"
pg_migrate llm "{ROOT}/llm/sql"
for role in llm_router llm_helper; do pg_allow_account llm $role {getpass.getuser()} homelab_llm test; done""")

    @classmethod
    def bash(cls, script):
        return subprocess.run(["bash", "-c", PRETEND + script], env=cls.pg.env | {"BOX": str(cls.box)},
                              capture_output=True, text=True)

    def ok(self, script):
        done = self.bash(script)
        self.assertEqual(done.returncode, 0, done.stderr)
        return done.stdout


class Install(InstallCase):
    def test_the_account_gets_in_as_its_role_and_no_further(self):
        self.assertEqual(self.done.returncode, 0, self.done.stderr)
        for role in ("llm_router", "llm_helper"):
            self.ok(f"pg_check_access llm {role} me")

    def test_running_again_changes_nothing(self):
        files = [self.pg.root / "data" / name for name in ("pg_hba.conf", "pg_ident.conf")]
        before = [file.read_text() for file in files]
        self.assertEqual(before[0].count("llm_router"), 1)
        self.ok(f"""pg_role llm_router; pg_database llm postgres; pg_migrate llm "{ROOT}/llm/sql"
pg_allow_account llm llm_router {getpass.getuser()} homelab_llm test""")
        self.assertEqual([file.read_text() for file in files], before)

    def test_a_role_with_a_right_too_many_is_found_and_loses_it(self):
        self.pg.sql("postgres", "ALTER ROLE llm_helper CREATEDB")
        self.assertIn("other rights", self.bash("pg_check_access llm llm_helper me").stderr)
        self.ok("pg_role llm_helper; pg_check_access llm llm_helper me")

    def test_the_append_only_check(self):
        self.ok("_llm_append_only me llm_router requests")
        self.pg.sql("llm", "GRANT DELETE ON requests TO llm_router")
        self.addCleanup(self.pg.sql, "llm", "REVOKE DELETE ON requests FROM llm_router")
        self.assertIn("may change requests", self.bash("_llm_append_only me llm_router requests").stderr)

    def test_a_server_on_the_network_is_refused(self):
        self.ok("ss() { echo 'LISTEN 0 1 127.0.0.1:8018 0.0.0.0:*'; }; pg_check_socket_only")
        done = self.bash("ss() { echo 'LISTEN 0 1 127.0.0.1:5432 0.0.0.0:*'; }; pg_check_socket_only")
        self.assertIn("must be unix socket only", done.stderr)


class OldLogs(InstallCase):
    def setUp(self):
        for table in ("calls", "sqlite_imports", "feedback, requests"):
            self.pg.sql("llm", f"TRUNCATE {table}")
        (self.box / "private/llm-helper").mkdir(parents=True)
        (self.box / "llm-router").mkdir()
        (self.box / "llm-helper").symlink_to("private/llm-helper")
        self.old = [self.box / "llm-router/router.db", self.box / "llm-helper/usage.db"]
        self.fill(self.old[0], [logs.OLD_REQUESTS, logs.OLD_FEEDBACK], "requests",
                  ("id1", "2026-12-01T10:00:00+00:00", "a", "easy", "local", None, "ok", 5, None, 1, 1))
        self.fill(self.old[1], [logs.OLD_CALLS], "calls",
                  ("2026-12-01T10:00:00+00:00", "llm", "box", "extract", "m", 5, 1, None, 1, 1, 100))
        self.addCleanup(subprocess.run, ["find", str(self.box), "-mindepth", "1", "-delete"], check=True)

    @staticmethod
    def fill(path, tables, table, row):
        conn = sqlite3.connect(path)
        for statement in tables:
            conn.execute(statement)
        conn.execute(f"INSERT INTO {table} VALUES ({', '.join('?' * len(row))})", row)
        conn.commit()
        conn.close()
        os.utime(path, (0, 0))

    def count(self, table):
        return self.pg.sql("llm", f"SELECT count(*) FROM {table}")

    def test_the_old_logs_move_over_and_the_files_stay_for_30_days(self):
        out = self.ok(f'llm_import_old_logs "{ROOT}"')
        self.assertLess(out.index("systemctl stop llm-helper llm-router"), out.index("requests: 1 rows added"))
        self.assertEqual((self.count("requests"), self.count("calls")), ("1", "1"))
        kept = [self.box / "old" / file.name for file in self.old]
        self.assertTrue(all(time.time() - file.stat().st_mtime < 60 for file in kept))  # the 30 days start now
        self.assertIn(f"d {self.box}/old 0700 root root m:30d", (self.box / "homelab-llm-sqlite.conf").read_text())
        self.assertEqual([p.name for p in self.box.iterdir() if p.name.startswith("llm-")], [])  # no empty folder, no dead link
        self.assertEqual(self.ok(f'llm_import_old_logs "{ROOT}"'), "")  # again: nothing to do, nothing stopped

    def test_a_failed_import_leaves_the_files_and_the_script_goes_on(self):
        self.old[1].write_text("not a database, and longer than nothing" * 50)
        out = self.ok(f'failed=; llm_import_old_logs "{ROOT}" || failed=1; echo "failed=$failed"')
        self.assertIn("failed=1", out)
        self.assertTrue(all(file.exists() for file in self.old))
        self.assertEqual(self.count("requests"), "0")

    def test_an_unfinished_write_is_not_imported(self):
        Path(f"{self.old[0]}-journal").write_text("x")
        self.assertIn("unfinished write", self.bash(f'llm_import_old_logs "{ROOT}"').stderr)
        self.assertEqual(self.count("requests"), "0")


if __name__ == "__main__":
    unittest.main()
