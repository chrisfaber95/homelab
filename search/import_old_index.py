"""homelab: moves the search index from its old SQLite file to PostgreSQL (HL-19), vectors included, so that the slow GPU
does not have to make them again. scripts/24-search.sh runs it once, as the indexing account:

  python3 import_old_index.py /var/lib/homelab-search/index.db [--dsn "dbname=search"]

One transaction: when a count differs, or the index in PostgreSQL is not empty, nothing is imported and the exit code is 1.
"""
import argparse
import array
import sqlite3
import sys

import psycopg2
import psycopg2.extras

from store import WRITER, as_vector, connect

BATCH = 500
FILES = "source, path, key, hash, indexed_at, chunks"
CHUNKS = "source, type, path, location, date, project, text, text_hash, embedding"


class ImportRefused(Exception):
    pass


def vector_text(blob):
    numbers = array.array("f")
    numbers.frombytes(blob)
    return as_vector(numbers)


def copy(source, cursor, table, columns, convert=lambda row: row):
    """Copies the rows in their old order, and compares the counts."""
    rows = source.execute(f"SELECT {columns} FROM {table} ORDER BY rowid")
    while batch := rows.fetchmany(BATCH):
        psycopg2.extras.execute_values(cursor, f"INSERT INTO {table} ({columns}) VALUES %s", [convert(r) for r in batch])
    cursor.execute(f"SELECT COUNT(*) FROM {table}")
    copied, expected = cursor.fetchone()[0], source.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
    if copied != expected:
        raise ImportRefused(f"{table}: {expected} rows in SQLite, {copied} in PostgreSQL")
    return copied


def run(path, dsn):
    """Returns {table: rows}."""
    source = sqlite3.connect(f"file:{path}?mode=ro", uri=True)
    conn = connect(dsn, WRITER)
    try:
        with conn, conn.cursor() as cursor:
            cursor.execute("SELECT EXISTS (SELECT FROM files) OR EXISTS (SELECT FROM meta)")
            if cursor.fetchone()[0]:
                raise ImportRefused("there is an index in PostgreSQL already")
            return {"meta": copy(source, cursor, "meta", "key, value"), "files": copy(source, cursor, "files", FILES),
                    "chunks": copy(source, cursor, "chunks", CHUNKS, lambda row: (*row[:-1], vector_text(row[-1])))}
    finally:
        conn.close()
        source.close()


def main():
    parser = argparse.ArgumentParser(description="Moves the old SQLite search index to PostgreSQL.")
    parser.add_argument("file")
    parser.add_argument("--dsn", default="dbname=search")
    options = parser.parse_args()
    try:
        counts = run(options.file, options.dsn)
    except (ImportRefused, sqlite3.Error, psycopg2.Error) as e:
        sys.exit(f"nothing imported: {e}")
    print("imported: " + ", ".join(f"{count} {table}" for table, count in counts.items()))


if __name__ == "__main__":
    main()
