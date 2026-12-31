"""homelab: what the search index reads: the files of each configured source, and the chunks of a file (docs/search.md).
Nothing here writes to a source."""
import fnmatch
import glob
import os
import re
import subprocess
import time
from pathlib import Path

from chunkers import chunk_code, chunk_markdown, chunk_transcript, front_matter, iso_date, transcript_turns

MAX_FILE_BYTES = 2_000_000


class Entry:
    """One file of a source: `rel` path, a cheap `key` that changes when the file does, and a reader."""

    def __init__(self, rel, key, read, mtime):
        self.rel, self.key, self.read, self.mtime = rel, key, read, mtime


def roots_of(src):
    out = []
    for pattern in src["paths"]:
        pattern = os.path.expanduser(pattern)
        if any(c in pattern for c in "*?["):
            out += sorted(p for p in glob.glob(pattern) if os.path.isdir(p))
        elif os.path.exists(pattern):
            out.append(pattern)
    return out


def _wanted(rel, src):
    parts = rel.split("/")
    for pat in src.get("exclude", []):
        if fnmatch.fnmatch(rel, pat) or any(fnmatch.fnmatch(p, pat) for p in parts):
            return False
    return any(fnmatch.fnmatch(rel, pat) for pat in src["include"])


def list_files(src, root):
    """Entries of one root, in a stable order. Directory sources walk the tree without following symlinks; a
    `git` source reads the files of a branch with git plumbing (ls-tree, cat-file): nothing is checked out."""
    if "git_branch" in src:
        yield from _git_entries(src, root)
        return
    skip_dirs = [p for p in src.get("exclude", []) if "*" not in p and "/" not in p]
    for dirpath, dirnames, filenames in os.walk(root, followlinks=False):
        dirnames[:] = sorted(d for d in dirnames if d not in skip_dirs)
        for name in sorted(filenames):
            full = os.path.join(dirpath, name)
            rel = os.path.relpath(full, root).replace(os.sep, "/")
            if not _wanted(rel, src) or os.path.islink(full):
                continue
            try:
                st = os.stat(full)
            except OSError:
                continue
            if st.st_size > src.get("max_bytes", MAX_FILE_BYTES):
                continue
            yield Entry(rel, f"{st.st_size}:{st.st_mtime_ns}", lambda p=full: Path(p).read_bytes(), st.st_mtime)


def _git(root, *args):
    return subprocess.run(["git", "-C", root, *args], check=True, capture_output=True, timeout=120).stdout


def _git_entries(src, root):
    ref = src["git_branch"]
    if src.get("fetch"):
        branch = ref.split("/", 1)[-1]
        # Updates only the local remote-tracking ref; nothing is pushed or written to the branch itself.
        subprocess.run(["git", "-C", root, "fetch", "--quiet", "origin", branch], capture_output=True, timeout=120)
    try:
        listing = _git(root, "ls-tree", "-r", "-z", ref)
    except (subprocess.CalledProcessError, FileNotFoundError, subprocess.TimeoutExpired):
        return
    for rec in listing.split(b"\0"):
        if not rec:
            continue
        meta, rel = rec.decode(errors="replace").split("\t", 1)
        sha = meta.split()[2]
        if _wanted(rel, src):
            yield Entry(rel, sha, lambda s=sha: _git(root, "cat-file", "blob", s), time.time())


# --- Chunks of one file

def project_for(src, root, rel, meta=None, first_turn=None, cwd=None):
    for rule in src.get("project_rules", []):
        if "frontmatter" in rule:
            if (meta or {}).get(rule["frontmatter"]):
                return meta[rule["frontmatter"]]
        elif "transcript" in rule:
            return transcript_project(cwd, first_turn, src)
        else:
            m = re.search(rule["match"], rel)
            if m:
                return m.expand(rule["project"])
    return src.get("project", "{root}").replace("{root}", os.path.basename(root.rstrip("/")))


def transcript_project(cwd, first_turn, src):
    """The repo of the session: the name in a "Taak voor de repo X:" prompt (inbox tasks), else the working folder."""
    m = re.search(r"repo\s+(\S+?):", first_turn or "")
    if m and (first_turn or "").startswith("user: Taak voor de repo"):
        return m.group(1)
    name = os.path.basename((cwd or "").rstrip("/"))
    return name if name and name != "repo" else src.get("fallback_project", "unknown")


def chunk_file(src, root, entry, data):
    """Yield (project, location, text, date) for one file, before scrubbing."""
    text = data.decode("utf-8", errors="replace")
    fdate = iso_date(entry.mtime)
    kind = src["kind"]
    if kind == "transcript":
        turns = list(transcript_turns(text))
        first = f"{turns[0][0]}: {turns[0][1]}" if turns else ""
        cwd = next((c for *_, c in turns if c), None)
        project = project_for(src, root, entry.rel, first_turn=first, cwd=cwd)
        for ch in chunk_transcript(text):
            yield project, ch["location"], ch["text"], ch["date"] or fdate
    elif kind in ("markdown", "memory"):
        meta, _ = front_matter(text)
        project = project_for(src, root, entry.rel, meta=meta)
        title = meta.get("title") or Path(entry.rel).stem
        for ch in chunk_markdown(text, title):
            yield project, ch["location"], ch["text"], ch["date"] or fdate
    elif kind == "code":
        project = project_for(src, root, entry.rel)
        for ch in chunk_code(text, Path(entry.rel).suffix or ".py"):
            yield project, ch["location"], ch["text"], fdate
    else:
        raise ValueError(f"unknown source kind {kind!r}")
