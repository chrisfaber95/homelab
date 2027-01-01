"""homelab: the search index in PostgreSQL, database `search` (HL-19, docs/search.md, "The database").

Two roles over the unix socket. `search_writer` indexes. `search_reader` answers questions and can only read. The index
is the schema `live`; a rebuild fills `building` next to it.
"""
import psycopg2
import psycopg2.extensions

LIVE, BUILDING = "live", "building"
WRITER, READER = "search_writer", "search_reader"
TABLES = ("meta", "files", "chunks")
FILTERS = ("project", "type", "source")
WRITE_LOCK = 1  # advisory lock in the database `search`: one sync or rebuild at a time


class IndexUnavailable(Exception):
    pass


def connect(dsn, role, schema=LIVE):
    try:
        return psycopg2.connect(dsn, user=role, connect_timeout=5, options=f"-c search_path={schema},public")
    except psycopg2.OperationalError as e:
        raise IndexUnavailable(f"the search index cannot be reached: {e}".strip()) from e


def as_vector(numbers):
    return "[" + ",".join(map(repr, numbers)) + "]"


class ChunkStore:
    """The writing side: what is indexed of each file, and its chunks. Nothing is kept until `commit`."""

    def __init__(self, dsn, schema=LIVE):
        self._conn = connect(dsn, WRITER, schema)

    def lock(self):
        """Held until `close`. A sync during a rebuild would write to the index that is about to go."""
        if not self._rows("SELECT pg_try_advisory_lock(%s)", (WRITE_LOCK,))[0][0]:
            raise IndexUnavailable("another sync or rebuild is running")
        self.commit()

    def _run(self, statement, args=()):
        with self._conn.cursor() as cursor:
            cursor.execute(statement, args)

    def _rows(self, statement, args=()):
        with self._conn.cursor() as cursor:
            cursor.execute(statement, args)
            return cursor.fetchall()

    def meta(self, key):
        rows = self._rows("SELECT value FROM meta WHERE key = %s", (key,))
        return rows[0][0] if rows else None

    def set_meta(self, key, value):
        self._run("INSERT INTO meta VALUES (%s, %s) ON CONFLICT (key) DO UPDATE SET value = excluded.value", (key, value))

    def sources(self):
        return [row[0] for row in self._rows("SELECT DISTINCT source FROM files")]

    def files(self, source):
        """{path: (key, hash)}"""
        return {path: (key, digest) for path, key, digest in
                self._rows("SELECT path, key, hash FROM files WHERE source = %s", (source,))}

    def embeddings(self, source, path):
        """{text hash: vector}, in the text form that goes back in without a change."""
        return dict(self._rows("SELECT text_hash, embedding::text FROM chunks WHERE source = %s AND path = %s", (source, path)))

    def drop_source(self, source):
        for table in ("chunks", "files"):
            self._run(f"DELETE FROM {table} WHERE source = %s", (source,))

    def remove_file(self, source, path):
        for table in ("chunks", "files"):
            self._run(f"DELETE FROM {table} WHERE source = %s AND path = %s", (source, path))

    def touch_file(self, source, path, key):
        self._run("UPDATE files SET key = %s WHERE source = %s AND path = %s", (key, source, path))

    def add_file(self, source, path, key, digest, count):
        self._run("INSERT INTO files (source, path, key, hash, chunks) VALUES (%s, %s, %s, %s, %s)",
                  (source, path, key, digest, count))

    def add_chunk(self, **row):
        self._run(f"INSERT INTO chunks ({', '.join(row)}) VALUES ({', '.join(['%s'] * len(row))})", list(row.values()))

    def start_building(self):
        """Empty tables like the live ones, for a rebuild. What an earlier, broken-off rebuild left behind goes."""
        self.drop_building()
        self._run(f"CREATE SCHEMA {BUILDING}")
        for table in TABLES:
            self._run(f"CREATE TABLE {BUILDING}.{table} (LIKE {LIVE}.{table} INCLUDING ALL)")
        self.commit()

    def drop_building(self):
        self._conn.rollback()
        self._run(f"DROP SCHEMA IF EXISTS {BUILDING} CASCADE")
        self.commit()

    def switch(self):
        """`building` becomes the live index, in one transaction: a search sees the old index or the new one."""
        self._run(f"GRANT USAGE ON SCHEMA {BUILDING} TO {READER}")
        self._run(f"GRANT SELECT ON ALL TABLES IN SCHEMA {BUILDING} TO {READER}")
        self._run(f"DROP SCHEMA {LIVE} CASCADE")
        self._run(f"ALTER SCHEMA {BUILDING} RENAME TO {LIVE}")
        self.commit()

    def commit(self):
        self._conn.commit()

    def close(self):
        self._conn.close()  # without a commit: what was not committed is gone


class ChunkReader:
    """The reading side. Its role has no right to write."""

    def __init__(self, dsn):
        self._conn = connect(dsn, READER)
        self._conn.autocommit = True  # each question sees the index as it is then, also after a switch

    def _rows(self, statement, args=()):
        with self._conn.cursor() as cursor:
            cursor.execute(statement, args)
            return cursor.fetchall()

    def meta(self, key):
        rows = self._rows("SELECT value FROM meta WHERE key = %s", (key,))
        return rows[0][0] if rows else None

    def nearest(self, vector, k, **filters):
        """The k chunks with the highest cosine similarity (the vectors have length 1), best first.

        Scores that are equal in four decimals count as equal: then the chunk that was indexed first wins."""
        chosen = {column: filters[column] for column in FILTERS if filters.get(column)}
        where = " AND ".join(f"{column} = %({column})s" for column in chosen) or "true"
        rows = self._rows(f"""SELECT -(embedding <#> %(vector)s::vector), source, type, path, location, date, project, text
                              FROM chunks WHERE {where} ORDER BY round(10000 * (embedding <#> %(vector)s::vector)), id LIMIT %(k)s""",
                          {**chosen, "vector": as_vector(vector), "k": k})
        keys = ("score", "source", "type", "path", "location", "date", "project", "text")
        return [dict(zip(keys, (round(score, 4), *rest))) for score, *rest in rows]

    def count(self):
        return self._rows("SELECT COUNT(*) FROM chunks")[0][0]

    def count_by(self, column):
        assert column in FILTERS
        return dict(self._rows(f"SELECT {column}, COUNT(*) FROM chunks GROUP BY {column} ORDER BY 2 DESC, 1"))

    def close(self):
        self._conn.close()


def dsn_name(dsn):
    return psycopg2.extensions.parse_dsn(dsn).get("dbname")
