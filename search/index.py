"""homelab: keeps the search index in line with its sources (H-012, index side; docs/search.md).

Reads the configured sources (sources.py, never writes to them), scrubs secrets from every chunk (scrub.py), embeds the
chunks with a local Ollama model (embedder.py) and stores them in PostgreSQL (store.py). A sync re-indexes only the files
that changed and forgets the ones that are gone. Searching is in query.py.
"""
import hashlib
import json
import os
import subprocess
import time
from pathlib import Path

from chunkers import CHUNKER_VERSION
from embedder import Embedder
from scrub import Scrubber
from sources import chunk_file, list_files, roots_of
from store import BUILDING, ChunkStore, as_vector

DEFAULT_CONFIG = Path(__file__).resolve().parent.parent / "config" / "search.json"


def load_config(path=None):
    path = Path(path or os.environ.get("SEARCH_CONFIG") or DEFAULT_CONFIG)
    conf = json.loads(path.read_text())
    conf["database"] = os.environ.get("SEARCH_DSN", conf["database"])
    if os.environ.get("OLLAMA_URL"):
        conf["embedding"]["url"] = os.environ["OLLAMA_URL"]
    return conf


class FingerprintMismatch(Exception):
    pass


def fingerprint(conf):
    """What the stored chunks and vectors depend on besides the sources."""
    blob = json.dumps({"model": conf["embedding"]["model"], "chunker": CHUNKER_VERSION,
                       "prefix": conf["embedding"].get("doc_prefix", ""), "scrub": conf["scrub"]}, sort_keys=True)
    return hashlib.sha256(blob.encode()).hexdigest()[:16]


def check_fingerprint(conf, stored):
    if stored != fingerprint(conf):
        raise FingerprintMismatch(
            "there is no index yet, or the embedding model, chunking rules or scrub patterns changed since it was built: "
            "run `homelab-search rebuild` (a sync never re-indexes everything by itself)")


class Indexer:
    def __init__(self, conf, store, embedder=None):
        self._conf, self._store = conf, store
        self._scrubber = Scrubber(conf["scrub"])
        self._embedder = embedder or Embedder(conf["embedding"])

    def sync(self, only=None, log=print):
        """Bring the index in line with the sources. Returns counts per action."""
        stored = self._store.meta("fingerprint")
        if stored is None:  # an empty index
            self._store.set_meta("fingerprint", fingerprint(self._conf))
        else:
            check_fingerprint(self._conf, stored)
        stats = {"files_indexed": 0, "files_unchanged": 0, "files_removed": 0, "chunks_embedded": 0,
                 "chunks_reused": 0, "sources_removed": 0}
        enabled = [s for s in self._conf["sources"] if s.get("enabled", True)]
        if not only:
            for name in set(self._store.sources()) - {s["name"] for s in enabled}:
                self._store.drop_source(name)  # switched off or removed from the config: its chunks go
                stats["sources_removed"] += 1
        for src in enabled:
            if not only or src["name"] == only:
                self._sync_source(src, stats, log)
        self._store.set_meta("last_sync", time.strftime("%Y-%m-%dT%H:%M:%S%z"))
        self._store.commit()
        return stats

    def _sync_source(self, src, stats, log):
        name, known, seen = src["name"], self._store.files(src["name"]), set()
        for root in roots_of(src):
            for entry in list_files(src, root):
                path = f"{os.path.basename(root.rstrip('/'))}/{entry.rel}" if src.get("multi_root") else entry.rel
                seen.add(path)
                if path in known and known[path][0] == entry.key:
                    stats["files_unchanged"] += 1
                    continue
                try:
                    data = entry.read()
                except (OSError, subprocess.SubprocessError):
                    continue  # unreadable now: keep what we have, try again next time
                digest = hashlib.sha256(data).hexdigest()
                if path in known and known[path][1] == digest:  # touched, not changed
                    self._store.touch_file(name, path, entry.key)
                    stats["files_unchanged"] += 1
                    continue
                self._index_file(src, path, entry.key, digest, self._rows(src, root, entry, data), stats)
                log(f"indexed {name}: {path}")
        for path in set(known) - seen:
            self._store.remove_file(name, path)
            stats["files_removed"] += 1
            log(f"removed {name}: {path}")
        self._store.commit()

    def _rows(self, src, root, entry, data):
        """[(project, location, text, date)] of one file, without secrets."""
        rows = []
        for project, location, text, date in chunk_file(src, root, entry, data):
            text = self._scrubber.scrub(text).replace("\0", "").strip()  # PostgreSQL text has no NUL
            if text:
                rows.append((project, self._scrubber.scrub(location).replace("\0", ""), text, date))
        return rows

    def _index_file(self, src, path, key, digest, rows, stats):
        name, old = src["name"], self._store.embeddings(src["name"], path)
        hashes = [hashlib.sha256(text.encode()).hexdigest() for _, _, text, _ in rows]
        todo = sorted({h: row[2] for h, row in zip(hashes, rows) if h not in old}.items())
        self._store.commit()  # no open transaction while the slow embedding runs
        vectors = self._embedder.documents([text for _, text in todo]) if todo else []
        old.update((h, as_vector(vector)) for (h, _), vector in zip(todo, vectors))
        stats["chunks_embedded"] += len(todo)
        stats["chunks_reused"] += len(rows) - len(todo)
        # Everything is embedded before the old rows are touched: a failed embedding leaves the file as it was.
        self._store.remove_file(name, path)
        for (project, location, text, date), h in zip(rows, hashes):
            self._store.add_chunk(source=name, type=src["type"], path=self._scrubber.scrub(path), location=location,
                                  date=date, project=project, text=text, text_hash=h, embedding=old[h])
        self._store.add_file(name, path, key, digest, len(rows))
        self._store.commit()
        stats["files_indexed"] += 1


def sync(conf, embedder=None, only=None, log=print):
    store = ChunkStore(conf["database"])
    try:
        store.lock()
        return Indexer(conf, store, embedder).sync(only, log)
    finally:
        store.close()


def rebuild(conf, embedder=None, log=print):
    """Build a complete new index next to the old one and switch: the old index serves until the new one is whole."""
    live = ChunkStore(conf["database"])
    try:
        live.lock()
        live.start_building()
        try:
            building = ChunkStore(conf["database"], BUILDING)
            try:
                stats = Indexer(conf, building, embedder).sync(log=log)
            finally:
                building.close()
            live.switch()
        except BaseException:
            live.drop_building()
            raise
        return stats
    finally:
        live.close()
