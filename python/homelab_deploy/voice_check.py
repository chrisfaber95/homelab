"""Asks root for bin/homelab-voice-check (H-034) after a deploy of homelab or kitt. `deploy` can't make the check's call
to kitt itself, that needs kitt's account; touching this file starts homelab-voice-check.path."""
from .config import HOMELAB
from .log import log


class VoiceCheck:
    def __init__(self, state_folder):
        self._file = state_folder / "_voice-check-request"

    def request(self):
        try:
            self._file.touch()
        except OSError as e:
            log(HOMELAB, f"voice check not requested: {e}")
