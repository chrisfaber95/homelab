"""config/repos.conf in the deploy-clone of homelab: which repos the box follows, and how each one runs."""
import re
import sys

from .config import HOMELAB

KINDS = ("sync", "compose", "service")
NAME_RE = re.compile(r"^[a-z0-9][a-z0-9-]*$")


class RepoList:
    def __init__(self, path, homelab_repo):
        self._path, self.homelab_repo = path, homelab_repo

    def exists(self):
        return self._path.exists()

    def load(self):
        """[(name, repo, kind)]. A line that can't be read is skipped, so its app counts as no longer listed."""
        entries, seen = [], set()
        for n, line in enumerate(self._path.read_text().splitlines(), 1):
            line = line.split("#", 1)[0].strip()
            if not line:
                continue
            parts = line.split()
            if len(parts) != 3 or not NAME_RE.match(parts[0]) or parts[2] not in KINDS or parts[0] in seen:
                print(f"repos.conf regel {n} overgeslagen: {line!r}", file=sys.stderr)
                continue
            seen.add(parts[0])
            entries.append(tuple(parts))
        if HOMELAB not in seen:
            entries.insert(0, (HOMELAB, self.homelab_repo, "sync"))
        return entries
