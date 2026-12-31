from abc import ABC, abstractmethod


class InstantAction(ABC):
    """One entry of the list. `name` is what comes after `homelab-admin` on the command line."""
    name: str

    @abstractmethod
    def accepts(self, args):
        """Has this request the right shape? The values themselves are checked in `perform`."""

    @abstractmethod
    def perform(self, args):
        """Returns (result as text, does a rebuild need config/machine.conf to get this back). Raises Refused before
        anything happens; any other exception means it was tried and failed."""
