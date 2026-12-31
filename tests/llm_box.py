"""The database `llm` for the tests of the router and the helper: a throwaway PostgreSQL with the real roles and tables."""
import atexit
import functools
import subprocess
from pathlib import Path

from throwaway_postgres import ThrowawayPostgres

ROOT = Path(__file__).resolve().parent.parent
LIBRARY = ROOT / "scripts" / "lib" / "postgres.sh"


class _UntilExit:
    addClassCleanup = staticmethod(atexit.register)  # one server for all test classes of the run


@functools.cache
def server():
    return ThrowawayPostgres(_UntilExit)


def migrate(database, folder):
    """pg_migrate as the installer runs it, only as the test's own superuser."""
    script = f'set -euo pipefail; source "{LIBRARY}"; as_postgres() {{ "$@"; }}; pg_migrate "$1" "$2"'
    return subprocess.run(["bash", "-c", script, "bash", database, str(folder)], env=server().env,
                          capture_output=True, text=True)


def new_database(name="llm"):
    """An empty database with the tables of llm/sql."""
    box = server()
    for role in ("llm_router", "llm_helper"):
        if not box.sql("postgres", f"SELECT 1 FROM pg_roles WHERE rolname = '{role}'"):
            box.sql("postgres", f"CREATE ROLE {role} LOGIN")
    box.sql("postgres", f"DROP DATABASE IF EXISTS {name}")
    box.sql("postgres", f"CREATE DATABASE {name} TEMPLATE template0 ENCODING 'UTF8' LOCALE 'C.UTF-8'")
    done = migrate(name, ROOT / "llm" / "sql")
    if done.returncode:
        raise RuntimeError(done.stderr)
    return name


def dsn(role, name="llm"):
    return f"host={server().root} dbname={name} user={role}"


CLOSED = "host=/nonexistent dbname=llm user=llm_router"  # what a stopped PostgreSQL looks like: no socket
