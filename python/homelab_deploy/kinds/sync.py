"""Kind `sync`: only the deploy-clone is kept up to date, so a synced commit is a deployed one."""
from homelab_shared.clock import now

from ..config import HOMELAB
from .deployer import Deployer


class SyncDeployer(Deployer):
    has_releases = False

    def __init__(self, clones, voice_check):
        self._clones, self._voice_check = clones, voice_check

    def observe(self, name, state):
        synced = state.get("synced_sha")
        if not synced or state.get("deployed_sha") == synced:
            return
        state.update(deployed_sha=synced, deployed_subject=self._clones.subject(name, synced),
                     last_deploy={"at": now(), "sha": synced, "ok": True, "message": "gesynct"})
        if name == HOMELAB:
            self._voice_check.request()
