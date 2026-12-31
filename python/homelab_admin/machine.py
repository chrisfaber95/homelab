"""What homelab-admin does to the box itself: the real one, or the pretend one of a test."""
import logging

from .authorized_keys import AuthorizedKeys
from .commands import CommandRunner
from .firewall import Firewall
from .notify import Notifier
from .reachability import Reachability

log = logging.getLogger(__name__)


class Machine:
    def __init__(self, config):
        self.runner = CommandRunner()
        self.firewall = Firewall(self.runner)
        self.reachability = Reachability(self.runner, self.firewall)
        self.notifier = Notifier(config.ntfy_port, config.ntfy_topic, config.ntfy_token_file)

    def authorized_keys(self, user):
        return AuthorizedKeys.of(user)

    def own_addresses(self):
        """On the tailnet."""
        return self.runner.run(["tailscale", "ip"], check=False)[1].split()


class PretendMachine:
    """Test mode: nothing needs root and nothing outside the folders of the test changes."""

    def __init__(self, config):
        self._keys_dir = config.test_mode.keys_dir
        self.runner = PretendRunner(config.test_mode.ufw_status)
        self.firewall = Firewall(self.runner)
        self.reachability = PretendReachability(config.test_mode.reachable)
        self.notifier = PretendNotifier()

    def authorized_keys(self, user):
        return AuthorizedKeys(self._keys_dir / "authorized_keys")

    def own_addresses(self):
        return []


class PretendRunner(CommandRunner):
    """Only logs what would run, except for what a test wants to see happen."""

    def __init__(self, ufw_status):
        self._ufw_status = ufw_status

    def run(self, command, **options):
        log.info("FAKE: %s", " ".join(command))
        return 0, self._ufw_status if command == ["ufw", "status"] else ""

    def run_in_test_mode_too(self, command, **options):
        return super().run(command, **options)


class PretendReachability:
    def __init__(self, reachable):
        self._reachable = reachable

    def problem(self):
        return None if self._reachable else "testmodus: onbereikbaar"


class PretendNotifier:
    def send(self, title, message, **options):
        log.info("MELDING: %s | %s", title, message)
