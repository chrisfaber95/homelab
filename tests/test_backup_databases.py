"""homelab-backup (HL-23): dumps of the databases of the games, restored and compared. A real PostgreSQL server for the
test; `docker` is a small script that runs the command on that server. Run: python3 -m unittest discover -s tests"""
import json
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from throwaway_postgres import ThrowawayPostgres

ROOT = Path(__file__).resolve().parent.parent
DOCKER = """#!/usr/bin/env bash
echo "$*" >> "{root}/docker-calls"
case $1 in
  ps) [[ -e "{root}/container-down" ]] || echo abc123 ;;
  exec) shift 2; exec "$@" ;;
esac
"""


class Dumps(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.pg = ThrowawayPostgres(cls)
        for name, rows in (("ashfall", 250), ("pixelquest", 40)):
            cls.pg.run("createdb", name)
            cls.pg.sql(name, f"create table player as select n, 'p' || n as name from generate_series(1, {rows}) n")

    def setUp(self):
        self.root = Path(tempfile.mkdtemp(prefix="backup-db-"))
        self.addCleanup(shutil.rmtree, self.root, ignore_errors=True)
        docker = self.root / "docker"
        docker.write_text(DOCKER.format(root=self.root))
        docker.chmod(0o755)
        (self.root / "file").write_text("x")
        self.list("pg_dump: ashfall", "docker_pg_dump: pixel-quest db postgres pixelquest")

    def list(self, *lines):
        (self.root / "backup.list").write_text("\n".join([str(self.root / "file"), *lines]) + "\n")

    def backup(self):
        done = subprocess.run([sys.executable, ROOT / "bin" / "homelab-backup", "run"], capture_output=True, text=True, env={
            **self.pg.env, "BACKUP_LIST": str(self.root / "backup.list"), "BACKUP_DIR": str(self.root / "backups"),
            "BACKUP_STATUS": str(self.root / "status.json"), "PG_RUN": "env", "DOCKER_RUN": str(self.root / "docker")})
        return done, json.loads((self.root / "status.json").read_text())

    def restored_rows(self, dump):
        """Restore into an empty database and read the whole table."""
        self.pg.run("createdb", "restore_test")
        try:
            self.pg.run("pg_restore", "--dbname", "restore_test", "--no-owner", "--exit-on-error", dump)
            return self.pg.sql("restore_test", "select * from player order by n")
        finally:
            self.pg.run("dropdb", "restore_test")

    def test_both_games_come_back_row_by_row(self):
        done, status = self.backup()
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual([name.split(".")[1] for name in status["dumps"]], ["ashfall", "pixelquest"])
        for name in status["dumps"]:
            dump, database = self.root / "backups" / name, name.split(".")[1]
            self.assertEqual(dump.stat().st_mode & 0o777, 0o600)
            rows = self.restored_rows(dump)
            self.assertEqual(rows, self.pg.sql(database, "select * from player order by n"))
        self.assertEqual(list((self.root / "backups").glob(".*")), [])

    def test_container_that_is_down_fails_the_status_but_not_the_other_dump(self):
        (self.root / "container-down").touch()
        done, status = self.backup()
        self.assertEqual(done.returncode, 1)
        self.assertFalse(status["ok"])
        self.assertIn("pixel-quest/db is not running", status["error"])
        self.assertEqual([name.split(".")[1] for name in status["dumps"]], ["ashfall"])

    def test_failed_dump_fails_the_status_and_leaves_no_file(self):
        self.list("docker_pg_dump: pixel-quest db postgres gone", "pg_dump: ashfall")
        done, status = self.backup()
        self.assertEqual(done.returncode, 1)
        self.assertFalse(status["ok"])
        self.assertIn("pg_dump gone", status["error"])
        self.assertEqual(len(status["dumps"]), 1)
        self.assertEqual([f.name for f in (self.root / "backups").iterdir() if "gone" in f.name], [])

    def test_database_that_was_never_made_is_missing(self):
        self.list("pg_dump: nothing_here")
        done, status = self.backup()
        self.assertEqual(done.returncode, 0)
        self.assertEqual(status["missing"], ["database nothing_here"])

    def test_wrong_line_fails_the_status(self):
        for line in ("pg_dump: x'; drop database ashfall", "docker_pg_dump: pixel-quest db", "pg_dump:"):
            with self.subTest(line=line):
                self.list(line)
                done, status = self.backup()
                self.assertEqual(done.returncode, 1)
                self.assertIn("backup.list", status["error"])

    def test_no_password_on_a_command_line_or_in_the_output(self):
        done, _ = self.backup()
        seen = (self.root / "docker-calls").read_text() + done.stdout + done.stderr
        self.assertNotIn("PASSWORD", seen.upper())


class TheRealList(unittest.TestCase):
    def test_names_the_databases_of_the_games(self):
        lines = (ROOT / "config" / "backup.list").read_text().splitlines()
        self.assertIn("pg_dump: ashfall", lines)
        self.assertIn("docker_pg_dump: pixel-quest db pixelquest pixelquest", lines)


if __name__ == "__main__":
    unittest.main()
