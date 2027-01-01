"""Kind `service`: a systemd unit homelab-app-<name>, built with npm or with deploy/<name>.build of the homelab repo."""
import hashlib
import time

from ..commands import NotInstalled, StepError, run
from .deployer import Deployer

BUILD_TIMEOUT = 20 * 60


def unit(name):
    return f"homelab-app-{name}.service"


class ServiceDeployer(Deployer):
    def __init__(self, systemctl, settle_seconds, scripts, cache):
        """`scripts`: the folder with <name>.build files. `cache`: a folder per repo that survives releases."""
        self._systemctl, self._settle_seconds = systemctl, settle_seconds
        self._scripts, self._cache = scripts, cache

    def build_mark(self, name):
        """The hash of the build script: a changed script means another build."""
        script = self._script(name)
        return hashlib.sha256(script.read_bytes()).hexdigest() if script.is_file() else ""

    def build(self, name, release):
        script = self._script(name)
        if script.is_file():
            # The cache (such as cargo's target folder) saves compiling every dependency again for each commit.
            cache = self._cache / name
            cache.mkdir(parents=True, exist_ok=True)
            run(["bash", str(script)], cwd=release, timeout=BUILD_TIMEOUT, env={"BUILD_CACHE": str(cache)})
        elif (release / "package.json").is_file():
            run(["npm", "ci", "--no-audit", "--no-fund"], cwd=release, timeout=BUILD_TIMEOUT)
            run(["npm", "run", "build", "--if-present"], cwd=release, timeout=BUILD_TIMEOUT)

    def start(self, name, release):
        if self._state(name).get("LoadState") != "loaded":
            raise NotInstalled(f"{unit(name)} is niet geïnstalleerd: zet deploy/{name}.service in de homelab-repo "
                               "en draai scripts/18-projects.sh")
        self._restart(name)
        restarts = self._state(name).get("NRestarts")
        time.sleep(self._settle_seconds)
        after = self._state(name)
        if after.get("ActiveState") != "active" or after.get("NRestarts") != restarts:
            raise StepError(f"{unit(name)} bleef niet draaien ({after.get('ActiveState')}); "
                            f"zie journalctl -u {unit(name)}")

    def go_back(self, name, release):
        self._restart(name)

    def stop(self, name, current):
        run([self._systemctl, "stop", unit(name)])

    def _script(self, name):
        return self._scripts / f"{name}.build"

    def _restart(self, name):
        run([self._systemctl, "restart", unit(name)])

    def _state(self, name):
        out = run([self._systemctl, "show", unit(name), "-p", "LoadState", "-p", "ActiveState", "-p", "NRestarts"])
        return dict(line.split("=", 1) for line in out.splitlines() if "=" in line)
