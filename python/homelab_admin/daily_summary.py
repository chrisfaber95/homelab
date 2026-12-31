"""Once a day: a message with what changed and what waits."""
import json
from datetime import datetime, timedelta, timezone

STATE = "summary"


class DailySummary:
    def __init__(self, hour, checks_file, store, change_log, machine_list, apt, notifier):
        self._hour, self._checks_file, self._store = hour, checks_file, store
        self._log, self._machine_list, self._apt, self._notifier = change_log, machine_list, apt, notifier

    def send_when_due(self):
        local = datetime.now().astimezone()
        today = local.date().isoformat()
        if local.hour < self._hour or self._store.load(STATE, {}).get("date") == today:
            return
        self._notifier.send("homelab: daily summary", self._text(), priority=2)
        self._store.save(STATE, {"date": today})

    def _text(self):
        parts = [self._changes()]
        for label, items, separator in (
                ("Not in the repo yet", self._machine_list.unrecorded(self._log), "; "),
                ("Checks not fine", self._failing_checks(), "; "),
                ("Kernel/NVIDIA updates wait for you", self._apt.upgrades_for_chris()[:8], " ")):
            if items:
                parts.append(f"{label}: {separator.join(items)}")
        return "\n".join(parts)

    def _changes(self):
        since = datetime.now(timezone.utc) - timedelta(days=1)
        entries = [entry for entry in self._log.entries() if datetime.fromisoformat(entry["at"]) >= since]
        lines = [f"{'ok' if entry.get('ok') else 'ERROR'} {entry['kind']}: {what(entry)}" for entry in entries]
        return f"{len(entries)} change(s) in 24 hours:\n" + "\n".join(lines[-15:]) if entries else "Nothing changed."

    def _failing_checks(self):
        try:
            checks = json.loads(self._checks_file.read_text())
        except (OSError, ValueError):
            return []
        return [f"{name} ({check['status']} since {datetime.fromisoformat(check['since']).astimezone():%d-%m %H:%M})"
                for name, check in sorted(checks.items()) if check.get("status") != "OK"]


def what(entry):
    return entry.get("change") or " ".join([entry.get("action") or entry["kind"], *(entry.get("args") or [])])
