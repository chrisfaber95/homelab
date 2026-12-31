"""The releases: releases/<name>/<commit>, a plain copy of that commit, and the link `current` to the one in use."""
import shutil
import subprocess
import tempfile
from pathlib import Path

from .commands import StepError


class ReleaseStore:
    def __init__(self, folder, clones):
        self._folder, self._clones = folder, clones

    def path(self, name, sha):
        return self._folder / name / sha

    def current(self, name):
        return self._folder / name / "current"

    def make(self, name, sha, build_mark):
        """(release, has it been built). `build_mark` says how it is built: a release that was built another way starts
        again from the commit."""
        release = self.path(name, sha)
        mark = self._mark(release)
        if mark.exists() and mark.read_text().strip() == build_mark:
            return release, True
        shutil.rmtree(release, ignore_errors=True)
        release.parent.mkdir(parents=True, exist_ok=True)
        tmp = Path(tempfile.mkdtemp(dir=release.parent, prefix=f".{sha[:7]}-"))
        self._unpack(name, sha, tmp)
        tmp.chmod(0o755)  # mkdtemp makes it 0700, and a service may run as another account
        tmp.rename(release)
        return release, False

    def mark_built(self, release, build_mark):
        self._mark(release).write_text(build_mark)

    def point_current(self, name, sha):
        link, tmp = self.current(name), self._folder / name / ".current.tmp"
        tmp.unlink(missing_ok=True)
        tmp.symlink_to(sha)
        tmp.replace(link)  # in one step: the service always sees a whole release

    def prune(self, name, keep):
        for d in (self._folder / name).iterdir():
            if d.is_dir() and not d.is_symlink() and d.name not in keep:
                shutil.rmtree(d, ignore_errors=True)

    def remove(self, name):
        shutil.rmtree(self._folder / name, ignore_errors=True)

    @staticmethod
    def _mark(release):
        return release / ".homelab-built"

    def _unpack(self, name, sha, folder):
        archive = subprocess.Popen(["git", "archive", "--format=tar", sha], cwd=self._clones / name,
                                   stdout=subprocess.PIPE)
        untar = subprocess.run(["tar", "-x", "-C", str(folder)], stdin=archive.stdout, capture_output=True, text=True)
        archive.stdout.close()
        if archive.wait() != 0 or untar.returncode != 0:
            shutil.rmtree(folder, ignore_errors=True)
            raise StepError(f"git archive {sha[:7]} mislukt: {untar.stderr.strip()}")
