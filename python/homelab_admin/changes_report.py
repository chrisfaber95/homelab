"""`homelab-admin changes`: the change log as text."""

INDENT = " " * 37


def changes_text(entries, limit):
    """Newest first; `limit` 0 is all of them."""
    lines = [line for entry in reversed(entries[-limit:]) for line in entry_lines(entry)]
    return "\n".join(lines) or "Nog geen wijzigingen."


def entry_lines(entry):
    yield f"{entry['at']}  {'ok  ' if entry.get('ok') else 'FOUT'}  {entry['kind']:9} {subject(entry)}"
    if entry.get("result"):
        yield f"{INDENT}{entry['result'][:150]}"
    if entry.get("health_ok") is False:
        yield f"{INDENT}health check faalde: {'; '.join(entry.get('health_failing') or [])}"


def subject(entry):
    if entry["kind"] in ("instant", "refused"):
        return (f"{entry.get('action')} {' '.join(entry.get('args') or [])} — {entry.get('reason') or ''} "
                f"[{entry.get('user', '?')}]")
    if entry["kind"] == "machine":
        return "machine.conf"
    return f"{entry['change']}: {entry.get('summary', '')}"
