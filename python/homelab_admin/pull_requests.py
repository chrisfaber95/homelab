"""A message for every new pull request on homelab: merging one is what lets it run as root."""
from homelab_shared.github import GitHubError

STATE = "prs"


class PullRequestNotifier:
    def __init__(self, repo, github, store, notifier):
        self._repo, self._github, self._store, self._notifier = repo, github, store, notifier

    def notify_new(self):
        seen = self._store.load(STATE, {"seen": [], "error": None})
        try:
            found = self._github.get(f"repos/{self._repo}/pulls?state=open&per_page=50")
            if found is None:
                raise GitHubError("GitHub API: HTTP 404")
        except GitHubError as e:
            self._store.save(STATE, {**seen, "error": str(e)})
            return
        # Only those of the repo's owner (and the inbox, which uses the owner's token): a public repo also gets pull
        # requests from others, and those would put a title of their own choice on the phone.
        owner = self._repo.split("/")[0].lower()
        new = [pr for pr in found if pr["user"]["login"].lower() == owner and pr["number"] not in seen["seen"]]
        for pr in new:
            self._notifier.send(f"PR #{pr['number']}: {pr['title']}"[:120], "Ready to review; merging = approving.",
                                click=pr["html_url"],
                                actions=[{"action": "view", "label": "Open", "url": pr["html_url"]}])
        self._store.save(STATE, {"seen": (seen["seen"] + [pr["number"] for pr in new])[-200:], "error": None})
