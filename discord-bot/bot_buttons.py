"""Buttons that wait for a press. Only in memory: after a restart a button says that it has expired."""
import secrets


class PendingButtons:
    def __init__(self, clock):
        self._clock = clock
        self._waiting = {}  # key -> (kind, data, when it expires)

    def hold(self, kind, data, seconds):
        """The id for a new button, `<kind>:<key>`."""
        now = self._clock()
        self._waiting = {key: item for key, item in self._waiting.items() if item[2] > now}
        cid = f"{kind}:{secrets.token_hex(6)}"
        self.hold_again(cid, data, seconds)
        return cid

    def hold_again(self, cid, data, seconds):
        """Its action failed, so the button works once more."""
        kind, _, key = cid.partition(":")
        self._waiting[key] = (kind, data, self._clock() + seconds)

    def take(self, cid):
        """What the button holds, or None when it has expired. It works once."""
        kind, _, key = cid.partition(":")
        item = self._waiting.pop(key, None)
        return item[1] if item and item[0] == kind and item[2] > self._clock() else None
