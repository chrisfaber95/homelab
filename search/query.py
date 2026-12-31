"""homelab: finds the chunks closest to a question (docs/search.md). Reads the index with a role that can only read."""
from embedder import Embedder
from index import check_fingerprint
from scrub import Scrubber
from store import ChunkReader, dsn_name


class SearchQuery:
    def __init__(self, conf, embedder=None):
        self._conf = conf
        self.scrubber = Scrubber(conf["scrub"])
        self._embedder = embedder or Embedder(conf["embedding"])
        self._reader = ChunkReader(conf["database"])

    def query(self, text, k=8, project=None, type=None, source=None):
        """The k chunks closest to `text`, best first, optionally filtered by project, source type or source name."""
        check_fingerprint(self._conf, self._reader.meta("fingerprint"))  # other vectors would rank nonsense
        vector = self._embedder.query(self.scrubber.scrub(text))
        return self._reader.nearest(vector, k, project=project, type=type, source=source)

    def status(self):
        return {"db": dsn_name(self._conf["database"]), "chunks": self._reader.count(),
                "last_sync": self._reader.meta("last_sync"),
                **{f"by_{column}": self._reader.count_by(column) for column in ("source", "type", "project")}}

    def close(self):
        self._reader.close()
