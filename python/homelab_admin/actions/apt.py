"""Packages, only from Ubuntu's own repositories, and never the kernel or NVIDIA: those stay Chris's (F-016)."""
import re
from pathlib import Path

from ..errors import Refused

HANDWORK_RE = re.compile(r"^(linux-|(lib)?nvidia-|xserver-xorg-video-nvidia)")


def is_handwork(name):
    return bool(HANDWORK_RE.match(name))


class Apt:
    def __init__(self, runner):
        self._runner = runner

    def fresh_packages(self):
        """apt's list of packages, after an update."""
        self._runner.run(["apt-get", "update", "-q"], timeout=600)
        return self.packages()

    def packages(self):
        import apt  # python3-apt: only there on the box, not where the tests run
        return apt.Cache()

    def install(self, packages, options, names):
        """What was marked in `packages`, once apt's whole plan is allowed. Returns the names that change."""
        planned = self._allowed_plan(packages)
        if planned:
            self._runner.run(["apt-get", "-y", "-q", "--no-remove", "-o", "Dpkg::Options::=--force-confold",
                              "install", *options, "--", *names], env={"DEBIAN_FRONTEND": "noninteractive"})
        return planned

    def upgrades_for_chris(self):
        """Kernel and NVIDIA updates that wait; empty when apt can't say."""
        try:
            return sorted(package.name for package in self.packages()
                          if package.is_upgradable and is_handwork(package.name))
        except Exception:
            return []

    @staticmethod
    def from_ubuntu(version):
        return any(origin.origin == "Ubuntu" and origin.site.endswith("ubuntu.com") and origin.trusted
                   for origin in version.origins)

    @staticmethod
    def is_security_update(package):
        codename = re.search(r"^VERSION_CODENAME=(\S+)", Path("/etc/os-release").read_text(), re.M).group(1)
        return package.is_upgradable and any(origin.origin == "Ubuntu" and origin.archive == f"{codename}-security"
                                             for origin in package.candidate.origins)

    def _allowed_plan(self, packages):
        """Nothing removed, everything from Ubuntu, no kernel or NVIDIA, also not as a dependency."""
        planned = packages.get_changes()
        for package in planned:
            if package.marked_delete:
                raise Refused(f"apt zou {package.name} verwijderen: alleen via een PR")
            if is_handwork(package.name):
                raise Refused(f"apt zou {package.name} installeren of bijwerken: kernel en NVIDIA blijven handwerk")
            if not self.from_ubuntu(package.candidate):
                raise Refused(f"{package.name} komt niet uit Ubuntu's eigen repo's")
        return [package.name for package in planned]
