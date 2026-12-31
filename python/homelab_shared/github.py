"""Reading from the GitHub API with a token that sits in a file."""
import json
import urllib.error
import urllib.request
from pathlib import Path

DEFAULT_API = "https://api.github.com"


class GitHubError(Exception):
    """GitHub could not be asked, or gave an answer that is of no use."""


class GitHubApi:
    def __init__(self, token_file, base_url=DEFAULT_API, user_agent="homelab"):
        self._token_file = Path(token_file)
        self._base_url = base_url.rstrip("/")
        self._user_agent = user_agent

    def get(self, path):
        """GET <base>/<path>: the parsed JSON, or None on a 404."""
        return self._ask(path, "GET", json.load)

    def post(self, path):
        """POST <base>/<path> without a body, for an action such as running CI again."""
        self._ask(path, "POST", lambda response: None)

    def _ask(self, path, method, read):
        """The token is read for every request, never kept."""
        try:
            request = urllib.request.Request(f"{self._base_url}/{path}", method=method, headers={
                "Authorization": f"Bearer {self._token_file.read_text().strip()}",
                "Accept": "application/vnd.github+json", "X-GitHub-Api-Version": "2022-11-28",
                "User-Agent": self._user_agent})
            with urllib.request.urlopen(request, timeout=30) as response:
                return read(response)
        except urllib.error.HTTPError as e:
            if e.code == 404 and method == "GET":
                return None
            raise GitHubError(f"GitHub API {path}: HTTP {e.code}")
        except (OSError, ValueError) as e:
            raise GitHubError(f"GitHub API {path}: {e}")
