"""What every kind of repo can be asked. Here is the answer of a kind for which there is nothing to do."""


class Deployer:
    has_releases = True  # False: the deploy-clone is all there is

    def observe(self, name, state):
        """After each check of the repo: put what this kind knows in `state`."""

    def build_mark(self, name):
        """How this repo is built now. A release with another mark is built again."""
        return ""

    def build(self, name, release):
        raise NotImplementedError

    def start(self, name, release):
        """A StepError when it doesn't come up."""
        raise NotImplementedError

    def go_back(self, name, release):
        """Start `release` again after a newer one failed."""
        raise NotImplementedError

    def tidy(self, name):
        """After a deploy that worked."""

    def start_after_boot(self, name, current):
        pass

    def stop(self, name, current):
        """The repo left the list. `current`: the link to the release in use, if there is one."""
