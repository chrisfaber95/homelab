from .action import InstantAction
from .apt import is_handwork


class SecurityUpdateAction(InstantAction):
    name = "security-updates"

    def __init__(self, apt):
        self._apt = apt

    def accepts(self, args):
        return not args

    def perform(self, args):
        packages = self._apt.fresh_packages()
        waiting = [package.name for package in packages if self._apt.is_security_update(package)]
        chosen = [name for name in waiting if not is_handwork(name)]
        skipped = " ".join(name for name in waiting if is_handwork(name))
        if not chosen:
            return "geen beveiligingsupdates" + (f" (overgeslagen, handwerk: {skipped})" if skipped else ""), False
        for name in chosen:
            packages[name].mark_upgrade()
        self._apt.install(packages, ["--only-upgrade"], chosen)
        return f"bijgewerkt: {' '.join(chosen)}" + (f"; overgeslagen (handwerk): {skipped}" if skipped else ""), False
