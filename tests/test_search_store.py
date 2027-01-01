"""The search index in PostgreSQL (HL-19): searching during a rebuild.
Run: python3 -m unittest discover -s tests"""
import unittest

from test_search_index import SearchFixture

import index
import store


class Rebuild(SearchFixture):
    def setUp(self):
        super().setUp()
        self.sync()
        self.documents = self.emb.documents
        self.addCleanup(setattr, self.emb, "documents", self.documents)

    def schemas(self):
        return self.rows("SELECT nspname FROM pg_namespace WHERE nspname IN ('live', 'building')")

    def test_a_search_during_a_rebuild_uses_the_old_index(self):
        want, during = self.query("we chose postgres for storage"), []

        def documents(texts):
            during.append(self.query("we chose postgres for storage"))
            return self.documents(texts)
        self.emb.documents = documents
        index.rebuild(self.conf, self.emb, log=lambda *_: None)
        self.assertGreater(len(during), 1)
        self.assertTrue(all(hits == want for hits in during))
        self.assertEqual(self.query("we chose postgres for storage"), want)  # and the reader may read the new one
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
        self.assertTrue(self.query("postgres"))

    def test_a_sync_during_a_rebuild_is_refused(self):
        def documents(texts):
            with self.assertRaisesRegex(store.IndexUnavailable, "another sync or rebuild"):
                self.sync()
            return self.documents(texts)
        self.emb.documents = documents
        index.rebuild(self.conf, self.emb, log=lambda *_: None)


if __name__ == "__main__":
    unittest.main()
