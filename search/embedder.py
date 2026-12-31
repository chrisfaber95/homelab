"""homelab: turns text into vectors with a local Ollama model (docs/search.md)."""
import http.client
import json
import math
import time
import urllib.request


class Embedder:
    def __init__(self, conf):
        self.url = conf["url"].rstrip("/")
        self.model = conf["model"]
        self.batch = conf.get("batch", 16)
        self.max_chars = conf.get("max_chars", 6000)
        self.keep_alive = conf.get("keep_alive", "30s")
        self.timeout = conf.get("timeout", 120)
        self.doc_prefix = conf.get("doc_prefix", "")
        self.query_prefix = conf.get("query_prefix", "")

    def _embed(self, texts):
        body = json.dumps({"model": self.model, "input": texts, "keep_alive": self.keep_alive}).encode()
        req = urllib.request.Request(self.url + "/api/embed", body, {"Content-Type": "application/json"})
        for attempt in range(1, 5):
            try:
                with urllib.request.urlopen(req, timeout=self.timeout) as r:
                    vecs = json.load(r)["embeddings"]
                break
            except (OSError, http.client.HTTPException):
                # Ollama drops a request now and then while it swaps models on the small GPU: try again.
                if attempt == 4:
                    raise
                time.sleep(2 * attempt)
        if len(vecs) != len(texts):
            raise RuntimeError("embedding service returned the wrong number of vectors")
        return [normalize(v) for v in vecs]

    def documents(self, texts):
        out = []
        for i in range(0, len(texts), self.batch):
            out += self._embed([self.doc_prefix + t[:self.max_chars] for t in texts[i:i + self.batch]])
        return out

    def query(self, text):
        return self._embed([self.query_prefix + text[:self.max_chars]])[0]


def normalize(v):
    n = math.sqrt(sum(x * x for x in v)) or 1.0
    return [x / n for x in v]
