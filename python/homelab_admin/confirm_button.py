"""The Confirm button in a message: a secret link that works for a few minutes."""
import secrets

from homelab_shared.clock import in_seconds


class ConfirmButtons:
    def __init__(self, host, port, seconds):
        self._base, self._seconds = f"http://{host}:{port}", seconds
        self.minutes = seconds // 60

    def new(self):
        """What to remember for a new request: {"key", "deadline"}."""
        return {"key": secrets.token_urlsafe(24), "deadline": in_seconds(self._seconds)}

    def actions(self, request_id, key):
        """The button itself, for Notifier.send."""
        return [{"action": "http", "label": "Confirm", "url": f"{self._base}/confirm/{request_id}/{key}",
                 "method": "POST", "clear": True}]
