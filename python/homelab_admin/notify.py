"""Messages to Chris's phone, through ntfy on this box."""
import json
import logging
import urllib.error
import urllib.request

log = logging.getLogger(__name__)


class Notifier:
    def __init__(self, port, topic, token_file):
        self._url, self._topic, self._token_file = f"http://127.0.0.1:{port}/", topic, token_file

    def send(self, title, message, click=None, actions=None, priority=3):
        """As JSON, so a title can hold any character. A message that can't be sent never fails a change."""
        body = {"topic": self._topic, "title": title, "message": message, "priority": priority, "tags": ["computer"]}
        if click:
            body["click"] = click
        if actions:
            body["actions"] = actions
        try:
            token = self._token_file.read_text().strip()
        except OSError:
            log.info("melding niet verstuurd (geen token): %s", title)
            return
        request = urllib.request.Request(self._url, data=json.dumps(body).encode(), method="POST", headers={
            "Authorization": f"Bearer {token}", "Content-Type": "application/json"})
        try:
            urllib.request.urlopen(request, timeout=10).close()
        except (urllib.error.URLError, OSError) as e:
            log.info("melding niet verstuurd (%s): %s", e, title)
