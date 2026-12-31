"""`homelab-admin status`: what waits for Chris, what failed and what is not in the repo yet."""
from .changes import STATE as APPLIED
from .loop import STATE as LOOP
from .pull_requests import STATE as PULL_REQUESTS
from .reruns import STATE as SCRIPTS


class StatusReport:
    def __init__(self, store, approved_main, confirmations, key_requests, machine_list, change_log):
        self._store, self._approved_main, self._confirmations = store, approved_main, confirmations
        self._key_requests, self._machine_list, self._log = key_requests, machine_list, change_log

    def read(self):
        """Returns (is everything fine, text)."""
        lines = [*self._main(), *self._waiting(), *self._failed()]
        error = self._store.load(PULL_REQUESTS, {}).get("error")
        if error:
            lines.append(f"PR-meldingen werken niet: {error} (het token heeft 'Pull requests: Read-only' nodig)")
        unrecorded = [f"NIET IN DE REPO: {line}" for line in self._machine_list.unrecorded(self._log)]
        lines += unrecorded or ["Alle directe wijzigingen staan in de repo."]
        bad = any(line.startswith(("WACHT", "MISLUKT", "NIET", "PR-", "MAIN IS")) for line in lines)
        return not bad, "\n".join([f"Dienst: laatste ronde {self._store.load(LOOP, {}).get('at', 'nooit')}", *lines])

    def _main(self):
        line = self._approved_main.status_line()
        return [line] if line else []

    def _waiting(self):
        for change, item in self._confirmations.waiting().items():
            yield f"WACHT OP BEVESTIGING: {change} ({item['summary']}), uiterlijk {item['deadline']}"
        for key, item in self._key_requests.waiting().items():
            yield (f"Sleutel wacht op bevestiging: {key} ({item['summary']}, {item['fingerprint']}), "
                   f"uiterlijk {item['deadline']}")

    def _failed(self):
        for change, item in self._store.load(APPLIED, {}).items():
            if not item.get("ok"):
                yield f"MISLUKT: {change} op {item['at']} (zie homelab-admin changes)"
        for name, item in self._store.load(SCRIPTS, {}).items():
            if item.get("running"):
                yield f"Script {name} draait sinds {item['at']}"
            elif not item.get("ok"):
                yield f"MISLUKT: script {name} op {item['at']} (zie homelab-admin changes)"
