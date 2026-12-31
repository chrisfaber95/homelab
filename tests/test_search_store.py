"""The search index in PostgreSQL (HL-19): the import of the old file, and searching during a rebuild.
Run: python3 -m unittest discover -s tests"""
import array
import sqlite3
import subprocess
import sys
import unittest

import shared_postgres
from test_search_index import SearchFixture

import import_old_index
import index
import store

OLD_TABLES = """
CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE files (source TEXT NOT NULL, path TEXT NOT NULL, key TEXT NOT NULL, hash TEXT NOT NULL,
  indexed_at TEXT NOT NULL, chunks INTEGER NOT NULL, PRIMARY KEY (source, path));
CREATE TABLE chunks (id INTEGER PRIMARY KEY, source TEXT NOT NULL, type TEXT NOT NULL, path TEXT NOT NULL,
  location TEXT NOT NULL, date TEXT, project TEXT NOT NULL, text TEXT NOT NULL, text_hash TEXT NOT NULL,
  embedding BLOB NOT NULL);"""


class Import(SearchFixture):
    def setUp(self):
        super().setUp()
        self.sync()
        self.expected = self.all_rows()
        self.old = self.tmp / "index.db"
        conn = sqlite3.connect(self.old)
        conn.executescript(OLD_TABLES)
        conn.executemany("INSERT INTO meta VALUES (?, ?)", self.rows("SELECT * FROM live.meta"))
        conn.executemany("INSERT INTO files VALUES (?, ?, ?, ?, ?, ?)",
                         self.rows("SELECT source, path, key, hash, '2026-12-01T03:15:00+0000', chunks FROM live.files"))
        for *row, vector in self.rows("SELECT id, source, type, path, location, date, project, text, text_hash, "
                                      "embedding::text FROM live.chunks ORDER BY id"):
            blob = array.array("f", map(float, vector.strip("[]").split(","))).tobytes()
            conn.execute("INSERT INTO chunks VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", (*row, blob))
        conn.commit()
        conn.close()
        self.vectors = self.rows("SELECT embedding::text FROM live.chunks ORDER BY id")
        shared_postgres.new_database("search", (), shared_postgres.ROOT / "search" / "sql")

    def test_every_chunk_arrives_with_its_vector_and_a_sync_has_nothing_to_do(self):
        counts = import_old_index.run(self.old, self.conf["database"])
        self.assertEqual(counts["chunks"], len(self.expected))
        self.assertEqual(self.all_rows(), self.expected)
        self.assertEqual(self.rows("SELECT embedding::text FROM live.chunks ORDER BY id"), self.vectors)
        self.emb.embedded.clear()
        self.assertEqual(self.sync()["files_indexed"], 0)
        self.assertEqual(self.emb.embedded, [])

    def test_an_existing_index_is_left_alone(self):
        import_old_index.run(self.old, self.conf["database"])
        done = subprocess.run([sys.executable, shared_postgres.ROOT / "search" / "import_old_index.py", self.old, "--dsn",
                               self.conf["database"]], capture_output=True, text=True)
        self.assertEqual((done.returncode, done.stderr), (1, "nothing imported: there is an index in PostgreSQL already\n"))
        self.assertEqual(self.all_rows(), self.expected)

    def test_a_count_that_differs_imports_nothing(self):
        box = shared_postgres.server()
        box.sql("search", "CREATE FUNCTION lose() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RETURN NULL; END'")
        box.sql("search", "CREATE TRIGGER lose BEFORE INSERT ON live.chunks FOR EACH ROW EXECUTE FUNCTION lose()")
        with self.assertRaisesRegex(import_old_index.ImportRefused, "chunks: .* 0 in PostgreSQL"):
            import_old_index.run(self.old, self.conf["database"])
        self.assertEqual(self.rows("SELECT * FROM live.files"), [])


class Rebuild(SearchFixture):
    def setUp(self):
        super().setUp()
        self.sync()
        self.documents = self.emb.documents
        self.addCleanup(setattr, self.emb, "documents", self.documents)

    def schemas(self):
        return self.rows("SELECT nspname FROM pg_namespace WHERE nspname IN ('live', 'building')")

    def test_a_search_during_a_rebuild_uses_the_old_index(self):
        want, during = self.query("we chose sqlite for storage"), []

        def documents(texts):
            during.append(self.query("we chose sqlite for storage"))
            return self.documents(texts)
        self.emb.documents = documents
        index.rebuild(self.conf, self.emb, log=lambda *_: None)
        self.assertGreater(len(during), 1)
        self.assertTrue(all(hits == want for hits in during))
        self.assertEqual(self.query("we chose sqlite for storage"), want)  # and the reader may read the new one
        self.assertEqual(self.schemas(), [("live",)])

    def test_a_failed_rebuild_leaves_the_old_index_in_use(self):
        before, calls = self.all_rows(), []

        def documents(texts):
            calls.append(texts)
            if len(calls) == 3:
                raise OSError("the GPU is gone")
            return self.documents(texts)
        self.emb.documents = documents
        with self.assertRaisesRegex(OSError, "GPU"):
            index.rebuild(self.conf, self.emb, log=lambda *_: None)
        self.assertEqual((self.all_rows(), self.schemas()), (before, [("live",)]))
        self.assertTrue(self.query("sqlite"))

    def test_a_sync_during_a_rebuild_is_refused(self):
        def documents(texts):
            with self.assertRaisesRegex(store.IndexUnavailable, "another sync or rebuild"):
                self.sync()
            return self.documents(texts)
        self.emb.documents = documents
        index.rebuild(self.conf, self.emb, log=lambda *_: None)


if __name__ == "__main__":
    unittest.main()
