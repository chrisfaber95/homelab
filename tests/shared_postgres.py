"""One throwaway PostgreSQL for all tests of a run that need a database with the real roles and tables."""
import atexit
import functools
import subprocess
from pathlib import Path

from throwaway_postgres import ThrowawayPostgres

ROOT = Path(__file__).resolve().parent.parent
LIBRARY = ROOT / "scripts" / "lib" / "postgres.sh"


class _UntilExit:
    addClassCleanup = staticmethod(atexit.register)


@functools.cache
def server():
    return ThrowawayPostgres(_UntilExit)


def migrate(database, folder):
    """pg_migrate as the installer runs it, only as the test's own superuser."""
    script = f'set -euo pipefail; source "{LIBRARY}"; as_postgres() {{ "$@"; }}; pg_migrate "$1" "$2"'
    return subprocess.run(["bash", "-c", script, "bash", database, str(folder)], env=server().env,
                          capture_output=True, text=True)


def new_database(name, roles, folder):
    """An empty database with the tables of the numbered SQL files in `folder`."""
    box = server()
    for role in roles:
        if not box.sql("postgres", f"SELECT 1 FROM pg_roles WHERE rolname = '{role}'"):
            box.sql("postgres", f"CREATE ROLE {role} LOGIN")
    box.sql("postgres", f"DROP DATABASE IF EXISTS {name} WITH (FORCE)")
    box.sql("postgres", f"CREATE DATABASE {name} TEMPLATE template0 ENCODING 'UTF8' LOCALE 'C.UTF-8'")
    done = migrate(name, folder)
    if done.returncode:
        raise RuntimeError(done.stderr)
