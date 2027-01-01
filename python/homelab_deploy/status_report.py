"""homelab-deploy status: per repo the deployed commit, the last sync and the last deploy."""
from homelab_shared.clock import seconds_since

from .loop import STATE as LOOP


def age(moment):
    if not moment:
        return "nooit"
    s = int(seconds_since(moment))
    return f"{s} s geleden" if s < 120 else f"{s // 60} min geleden" if s < 7200 else f"{s // 3600} u geleden"


def ci_line(state):
    """The latest commit of main: deployed, waiting for its CI, or skipped (with the run)."""
    ci, running = state["ci"], (state.get("deployed_sha") or "-")[:7]
    short, status = ci["sha"][:7], ci["status"]
    if status in ("ok", "none"):
        label = "no CI" if status == "none" else "CI green"
        return f"{short} deployed ({label})" if state.get("deployed_sha") == ci["sha"] else \
            f"{short} {label}, not deployed yet"
    if status == "waiting":
        return f"{short} waiting for CI ({ci['detail']}); {running} keeps running"
    what = {"cancelled": "not judged", "failed": "skipped, CI failed"}.get(status, "skipped, CI timed out")
    return f"{short} {what}: {ci['detail']} {ci.get('url') or ''}; {running} keeps running".replace("  ", " ")


class StatusReport:
    def __init__(self, store):
        self._store = store

    def text(self):
        """(the report, is everything in order)."""
        loop_line, fine = self._loop()
        lines = [loop_line, "", f"{'repo':20} {'soort':8} {'draait':9} {'laatste sync':16} laatste deploy"]
        for name in self._store.repos():
            state = self._store.read(name)
            lines += self._repo(name, state)
            fine = fine and not state.get("sync_error") and (state.get("last_deploy") or {"ok": True}).get("ok", False)
        return "\n".join(lines), bool(fine)

    def _loop(self):
        loop = self._store.read(LOOP)
        if not loop:
            return "homelab-deploy heeft nog nooit een ronde gedraaid.", False
        stale = seconds_since(loop["at"]) > max(180, 5 * loop.get("poll_seconds", 600))
        return (f"Sync-lus: laatste ronde {age(loop['at'])}"
                + ("  << LOOPT NIET (systemctl status homelab-deploy)" if stale else "")), not stale

    @staticmethod
    def _repo(name, state):
        last = state.get("last_deploy") or {}
        synced = "FOUT" if state.get("sync_error") else age(state.get("synced_at"))
        result = ("ok" if last.get("ok") else "FOUT") + f" {last.get('sha', '')[:7]}, {age(last.get('at'))}" \
            if last else "-"
        yield (f"{name:20} {state.get('kind', '?'):8} {(state.get('deployed_sha') or '-')[:7]:9} {synced:16} "
               f"{result}")
        if state.get("deployed_subject"):
            yield f"{'':20} {'':8} {state['deployed_subject'][:70]}"
        if state.get("ci"):
            yield f"{'':20} CI: {ci_line(state)}"
        if state.get("last_check"):
            check = state["last_check"]
            hint = f", last hint {age(state['last_hint_at'])}" if state.get("last_hint_at") else ""
            yield f"{'':20} last check {age(check['at'])} found {check['sha'][:7]} ({check['trigger']}){hint}"
        if state.get("sync_error"):
            yield f"{'':20} sync: {state['sync_error']}"
        if last and not last.get("ok"):
            yield f"{'':20} {last.get('message', '')}"
