"""homelab: the PostgreSQL database `llm`, where the router and the helper keep their logs (HL-18).

Over the unix socket. PostgreSQL trusts the account a service runs as (scripts/lib/llm-db.sh), so there is no login to store.
"""
import threading
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone

import psycopg2

CONNECT_SECONDS = 3
STATEMENT_MS = 5000


class LogUnavailable(Exception):
    """The database did not answer, or refused the statement."""


class LogDatabase:
    """One connection per operation: a local socket answers in milliseconds, and a restart of PostgreSQL needs no care."""

    def __init__(self, dsn):
        self._dsn = dsn
        self._lock = threading.Lock()
        self._lost = 0

    @contextmanager
    def cursor(self):
        """A transaction: committed at the end of the block, rolled back when it raises."""
        conn = None
        try:
            conn = psycopg2.connect(self._dsn, connect_timeout=CONNECT_SECONDS,
                                    options=f"-c statement_timeout={STATEMENT_MS} -c timezone=UTC")
            with conn, conn.cursor() as cursor:
                yield cursor
        except psycopg2.Error as e:
            raise LogUnavailable(str(e).strip()) from e
        finally:
            if conn is not None:
                conn.close()

    def insert(self, table, row):
        """Adds one row. `table` and the keys come from our own code, the values may be anything."""
        values = [_storable(v) if isinstance(v, str) else v for v in row.values()]
        try:
            with self.cursor() as cursor:
                cursor.execute(f"INSERT INTO {table} ({', '.join(row)}) VALUES ({', '.join(['%s'] * len(row))})", values)
        except LogUnavailable:
            with self._lock:
                self._lost += 1
            raise

    def state(self):
        """For /health: can this service log now, and how many rows were lost since it started."""
        try:
            with self.cursor() as cursor:
                cursor.execute("SELECT 1")
            error = None
        except LogUnavailable as e:
            error = str(e)
        return {"ok": error is None, "lost": self._lost, "error": error}


def _storable(text):
    """PostgreSQL takes no NUL and no half characters; a backend's error text can hold both."""
    return text.replace("\0", "").encode("utf-8", "replace").decode()


def since(days):
    return (datetime.now(timezone.utc) - timedelta(days=days)).replace(microsecond=0)


def stamp(ts):
    """The time as the pages and the API show it: UTC, whole seconds."""
    return ts.astimezone(timezone.utc).isoformat(timespec="seconds")
