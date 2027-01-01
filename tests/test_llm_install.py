"""The database part of scripts/17-llm.sh (HL-18): the real functions of scripts/lib/postgres.sh and llm-db.sh against a
throwaway PostgreSQL with peer authentication. Only what needs root is pretended: other accounts.
Run: python3 -m unittest discover -s tests"""
import getpass
import subprocess
import time
import unittest
from pathlib import Path

from throwaway_postgres import ThrowawayPostgres

ROOT = Path(__file__).resolve().parent.parent
PRETEND = f"""set -euo pipefail
source "{ROOT}/scripts/lib/postgres.sh"; source "{ROOT}/scripts/lib/llm-db.sh"
as_postgres() {{ PGUSER=postgres "$@"; }}
as_account() {{ shift; env -u PGUSER "$@"; }}
"""


class Install(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.pg = ThrowawayPostgres(cls)
        # As on the box: `postgres` gets in, everybody else only as the role with the name of their own account.
        (cls.pg.root / "data/pg_hba.conf").write_text("# rules\nlocal all postgres trust\nlocal all all peer\n")
        cls.pg.sql("postgres", "SELECT pg_reload_conf()")
        time.sleep(0.3)
        cls.done = cls.bash(f"""for role in llm_router llm_helper; do pg_role $role; done
pg_database llm postgres "TEMPLATE template0 ENCODING 'UTF8' LOCALE 'C.UTF-8'"
pg_migrate llm "{ROOT}/llm/sql"
for role in llm_router llm_helper; do pg_allow_account llm $role {getpass.getuser()} homelab_llm test; done""")

    @classmethod
    def bash(cls, script):
        return subprocess.run(["bash", "-c", PRETEND + script], env=cls.pg.env, capture_output=True, text=True)

    def ok(self, script):
        done = self.bash(script)
        self.assertEqual(done.returncode, 0, done.stderr)
        return done.stdout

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


if __name__ == "__main__":
    unittest.main()
