"""A PostgreSQL server for one test class: its own folder and socket, gone afterwards."""
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


def binaries():
    folders = sorted(Path("/usr/lib/postgresql").glob("*/bin"), key=lambda p: int(p.parent.name), reverse=True)
    return next((folder for folder in folders if (folder / "initdb").exists()), None)


class ThrowawayPostgres:
    def __init__(self, test_class):
        self.bin = binaries()
        if not self.bin:
            if os.environ.get("CI") == "true":  # never skip silently where it counts
                raise RuntimeError("PostgreSQL is not installed")
            raise unittest.SkipTest("PostgreSQL is not installed")
        self.root = Path(tempfile.mkdtemp(prefix="pg-test-", dir="/tmp"))  # short: a socket path has a limit
        test_class.addClassCleanup(shutil.rmtree, self.root, ignore_errors=True)
        self.env = {**os.environ, "PATH": f"{self.bin}:{os.environ['PATH']}", "PGHOST": str(self.root), "PGUSER": "postgres"}
        self.run("initdb", "-D", self.root / "data", "-U", "postgres", "--auth=trust", "--encoding=UTF8")
        self.run("pg_ctl", "-D", self.root / "data", "-w", "-l", self.root / "log", "-o",
                 f"-c listen_addresses='' -c unix_socket_directories={self.root} -c fsync=off", "start")
        test_class.addClassCleanup(self.run, "pg_ctl", "-D", self.root / "data", "-m", "immediate", "stop")

    def run(self, *command, **options):
        done = subprocess.run([str(word) for word in command], env=self.env, capture_output=True, **options)
        if done.returncode != 0:
            raise RuntimeError(f"{command[0]}: {done.stderr.decode()}")
        return done.stdout.decode().strip()

    def sql(self, database, statement):
        return self.run("psql", "-AtXq", "-v", "ON_ERROR_STOP=1", "-d", database, "-c", statement)
