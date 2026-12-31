"""Messages to Chris's phone, through ntfy on this box."""
import json
import urllib.request


class Notifier:
    def __init__(self, port, topic, token_file, tag, report):
        """`tag`: the ntfy icon. `report` gets one line of text about a message that could not be sent."""
        self._url, self._topic, self._token_file = f"http://127.0.0.1:{port}/", topic, token_file
        self._tag, self._report = tag, report

    def send(self, title, message, click=None, actions=None, priority=3, tag=None):
        """As JSON, so a title can hold any character. True when it was sent; it never raises."""
        body = {"topic": self._topic, "title": title, "message": message, "priority": priority,
                "tags": [tag or self._tag]}
        if click:
            body["click"] = click
        if actions:
            body["actions"] = actions
        try:
            request = urllib.request.Request(self._url, data=json.dumps(body).encode(), method="POST", headers={
                "Authorization": f"Bearer {self._token_file.read_text().strip()}", "Content-Type": "application/json"})
            urllib.request.urlopen(request, timeout=10).close()
            return True
        except (OSError, ValueError) as e:
            self._report(f"message not sent ({e}): {title}")
            return False


class PretendNotifier:
    """For a test: only reports what would be sent."""

    def __init__(self, report):
        self._report = report

    def send(self, title, message, **options):
        self._report(f"MELDING: {title} | {message}")
        return True
