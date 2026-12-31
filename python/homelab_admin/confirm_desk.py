"""Everything that waits for Chris: changes to the network and new SSH keys."""
from .ssh_keys import PREFIX


class ConfirmDesk:
    def __init__(self, confirmations, key_requests):
        self._confirmations, self._key_requests = confirmations, key_requests

    def confirm(self, request_id, by):
        return self._for(request_id).confirm(request_id, by)

    def key_of(self, request_id):
        """The secret in the button's link, or None when this waits for nothing."""
        return self._for(request_id).waiting().get(request_id, {}).get("key")

    def check_deadlines(self):
        self._confirmations.expire()
        self._key_requests.expire()

    def _for(self, request_id):
        return self._key_requests if request_id.startswith(PREFIX) else self._confirmations
