"""homelab: moves the old SQLite logs of the router and the helper to PostgreSQL (HL-18).

scripts/lib/llm-db.sh runs it as `postgres`, on copies, while both services are stopped:

  python3 import_sqlite.py --router router.db --helper usage.db [--dsn "dbname=llm"]

One transaction for everything. When the counts of a table differ, nothing is imported and the exit code is 1. It keeps
the last row it took from a table, so a second run only adds what came after it.
"""
import argparse
import sqlite3
import sys

import psycopg2

REQUESTS = ("id", "ts", "caller", "tier", "backend", "escalated_from", "outcome", "duration_ms", "error", "prompt_tokens",
            "completion_tokens")
FEEDBACK = ("ts", "request_id", "caller", "tier", "backend", "note")
CALLS = ("ts", "caller", "device", "job", "model", "duration_ms", "ok", "error", "prompt_tokens", "completion_tokens",
         "gpu_pct")


class CountMismatch(Exception):
    pass


class SqliteImport:
    def __init__(self, cursor):
        self._cursor = cursor

    def table(self, source, table, columns):
        """Copies the rows after the last imported one, and compares the counts. Returns (new rows, all rows)."""
        self._cursor.execute("SELECT last_rowid, row_count FROM sqlite_imports WHERE table_name = %s", (table,))
        last, earlier = self._cursor.fetchone() or (0, 0)
        known = {row[1] for row in source.execute(f"PRAGMA table_info({table})")}
        picked = ", ".join(c if c in known else f"NULL AS {c}" for c in columns)  # a log from before request ids
        rows = source.execute(f"SELECT rowid, {picked} FROM {table} WHERE rowid > ? ORDER BY rowid", (last,)).fetchall()
        before = self._count(table)
        for _, *row in rows:
            self._cursor.execute(f"INSERT INTO {table} ({', '.join(columns)}) VALUES ({', '.join(['%s'] * len(columns))})",
                                 self._values(columns, row))
        added = self._count(table) - before
        in_file = source.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
        if earlier + added != in_file:
            raise CountMismatch(f"{table}: {in_file} rows in SQLite, {earlier + added} in PostgreSQL")
        self._cursor.execute("""INSERT INTO sqlite_imports (table_name, last_rowid, row_count) VALUES (%s, %s, %s)
                                ON CONFLICT (table_name) DO UPDATE SET last_rowid = excluded.last_rowid,
                                    row_count = excluded.row_count, imported_at = now()""",
                             (table, rows[-1][0] if rows else last, in_file))
        return added, in_file

    def _count(self, table):
        self._cursor.execute(f"SELECT COUNT(*) FROM {table}")
        return self._cursor.fetchone()[0]

    @staticmethod
    def _values(columns, row):
        cleaned = (v.replace("\0", "") if isinstance(v, str) else v for v in row)  # PostgreSQL text has no NUL
        return [bool(value) if column == "ok" else value for column, value in zip(columns, cleaned)]


def run(dsn, router=None, helper=None):
    """Returns {table: (new rows, all rows)}; raises, and imports nothing, when a count differs."""
    work = [(router, "requests", REQUESTS), (router, "feedback", FEEDBACK), (helper, "calls", CALLS)]
    result = {}
    conn = psycopg2.connect(dsn)
    try:
        with conn, conn.cursor() as cursor:
            job = SqliteImport(cursor)
            for path, table, columns in work:
                if path:
                    source = sqlite3.connect(f"file:{path}?mode=ro", uri=True)
                    try:
                        result[table] = job.table(source, table, columns)
                    finally:
                        source.close()
    finally:
        conn.close()
    return result


def main():
    parser = argparse.ArgumentParser(description="Moves the old SQLite logs to the PostgreSQL database llm.")
    parser.add_argument("--router", help="a copy of router.db")
    parser.add_argument("--helper", help="a copy of usage.db")
    parser.add_argument("--dsn", default="dbname=llm")
    options = parser.parse_args()
    try:
        result = run(options.dsn, options.router, options.helper)
    except (CountMismatch, sqlite3.Error, psycopg2.Error) as e:
        sys.exit(f"nothing imported: {e}")
    for table, (added, total) in result.items():
        print(f"{table}: {added} rows added, {total} in SQLite and {total} in PostgreSQL")


if __name__ == "__main__":
    main()
