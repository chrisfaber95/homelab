"""Kind `compose`: a compose project in the rootless Docker of `deploy`."""
import json

from homelab_shared.clock import now

from ..commands import StepError, run
from ..log import log
from .deployer import Deployer

COMPOSE_FILES = ("compose.yaml", "compose.yml", "docker-compose.yml", "docker-compose.yaml")
BUILD_TIMEOUT = 20 * 60


class ComposeDeployer(Deployer):
    def __init__(self, releases, env_dir):
        self._releases, self._env_dir = releases, env_dir

    def observe(self, name, state):
        """For homelab-health: do all containers run?"""
        state["running"], state["running_detail"] = self._running(name)
        state["running_at"] = now()

    def build(self, name, release):
        self._compose(name, release, "build", timeout=BUILD_TIMEOUT)

    def start(self, name, release):
        self._compose(name, release, "up", "-d", "--remove-orphans", "--wait", "--wait-timeout", "120")

    def go_back(self, name, release):
        self._compose(name, release, "up", "-d", "--remove-orphans", "--build")

    def tidy(self, name):
        try:
            run(["docker", "image", "prune", "-f"])  # images of earlier builds that nothing uses
        except StepError as e:
            log(name, f"oude images opruimen mislukt: {e}")

    def start_after_boot(self, name, current):
        try:
            self._compose(name, current, "up", "-d", "--remove-orphans", "--no-build")
        except StepError as e:
            log(name, f"opnieuw starten mislukt: {e}")

    def stop(self, name, current):
        """The volumes stay."""
        if current.exists():
            self._compose(name, current.resolve(), "down", "--remove-orphans", "--rmi", "local")

    def _running(self, name):
        """(do all containers run and is none unhealthy, one line about it)."""
        current = self._releases.current(name)
        if not current.exists():
            return False, "geen release"
        try:
            out = self._compose(name, current.resolve(), "ps", "--all", "--format", "json", timeout=60)
        except StepError as e:
            return False, str(e)
        rows = [json.loads(line) for line in out.splitlines() if line.strip().startswith("{")]
        if not rows:
            return False, "geen containers"
        bad = [f"{r.get('Service')}: {r.get('State')}{' (' + r['Health'] + ')' if r.get('Health') else ''}"
               for r in rows if r.get("State") != "running" or r.get("Health") == "unhealthy"]
        return not bad, "; ".join(bad) or f"{len(rows)} container(s) draaien"

    def _compose(self, name, release, *args, timeout=600):
        try:
            cmd = ["docker", "compose", "-p", name, "-f", str(self._file(release))]
            env_file = self._env_dir / f"{name}.env"
            if env_file.is_file():
                # Secrets don't belong in git, and a .env next to the compose file is gone after the next deploy. This
                # file fills ${VAR} in the compose file and the containers' environment (docs/projects.md).
                cmd += ["--env-file", str(env_file)]
            return run([*cmd, *args], cwd=release, timeout=timeout)
        except StepError as e:
            raise StepError(f"compose {args[0]}: {str(e).split(': ', 1)[-1]}")

    @staticmethod
    def _file(release):
        for name in COMPOSE_FILES:
            if (release / name).is_file():
                return release / name
        raise StepError(f"geen compose-bestand ({', '.join(COMPOSE_FILES)})")
