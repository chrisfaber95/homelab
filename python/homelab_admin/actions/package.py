import re

from ..errors import Refused
from .action import InstantAction
from .apt import is_handwork

PACKAGE_RE = re.compile(r"^[a-z0-9][a-z0-9+.-]{0,99}$")


class PackageAction(InstantAction):
    name = "package"

    def __init__(self, apt):
        self._apt = apt

    def accepts(self, args):
        return args[:1] == ["install"]

    def perform(self, args):
        names = args[1:]
        self._check(names)
        packages = self._apt.fresh_packages()
        for name in names:
            if name not in packages or not packages[name].candidate:
                raise Refused(f"pakket {name} bestaat niet")
            if not self._apt.from_ubuntu(packages[name].candidate):
                raise Refused(f"{name} komt niet uit Ubuntu's eigen repo's")
            packages[name].mark_install()
        installed = self._apt.install(packages, [], names)
        if not installed:
            return "al geïnstalleerd: " + " ".join(names), False
        return "geïnstalleerd: " + " ".join(installed), True

    @staticmethod
    def _check(names):
        if not names:
            raise Refused("geen pakket opgegeven")
        for name in names:
            if not PACKAGE_RE.match(name):
                raise Refused(f"ongeldige pakketnaam {name!r} (alleen namen, geen opties of bestanden)")
            if is_handwork(name):
                raise Refused(f"{name}: kernel en NVIDIA blijven handwerk")
