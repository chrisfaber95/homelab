"""The deploy-clones: one per repo, always exactly on a commit that the CI gate let through."""
import shutil

from .commands import StepError
from .log import log


def remote_url(repo):
    return repo if "://" in repo or repo.startswith("/") else f"https://github.com/{repo}.git"


class RepoSync:
    def __init__(self, folder, git):
        self._folder, self._git = folder, git

    def sync(self, name, repo, sha):
        """Puts the clone on `sha` and returns the commit it is on."""
        clone, git = self._folder / name, self._git
        if not (clone / ".git").is_dir():
            self._clone(name, remote_url(repo))
        local = git("rev-parse", "HEAD", cwd=clone).strip()
        if local != sha:
            self._fetch(clone, sha)
            git("reset", "--quiet", "--hard", sha, cwd=clone)
            log(name, f"{local[:7]} -> {sha[:7]}")
        if git("status", "--porcelain", "--ignored", cwd=clone).strip():
            # Nobody changes a deploy-clone; whatever is there goes.
            git("reset", "--quiet", "--hard", sha, cwd=clone)
            git("clean", "-ffdxq", cwd=clone)
            log(name, "lokale wijzigingen in de deploy-clone weggehaald")
        return git("rev-parse", "HEAD", cwd=clone).strip()

    def subject(self, name, sha):
        try:
            return self._git("log", "-1", "--format=%s", sha, cwd=self._folder / name).strip()
        except StepError:
            return ""

    def remove(self, name):
        shutil.rmtree(self._folder / name, ignore_errors=True)

    def _clone(self, name, url):
        shutil.rmtree(self._folder / name, ignore_errors=True)
        self._folder.mkdir(parents=True, exist_ok=True)
        self._git("clone", "--quiet", "--branch", "main", "--single-branch", url, str(self._folder / name), timeout=600)
        log(name, "gekloond")

    def _fetch(self, clone, sha):
        self._git("fetch", "--quiet", "origin", "main", cwd=clone, timeout=600)
        try:
            self._git("cat-file", "-e", f"{sha}^{{commit}}", cwd=clone)
        except StepError:
            self._git("fetch", "--quiet", "origin", sha, cwd=clone, timeout=600)
