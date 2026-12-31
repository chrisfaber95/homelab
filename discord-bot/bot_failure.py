"""What to tell Chris when the inbox refused or failed an action."""


def failure(status, body):
    err = str((body or {}).get("error") or f"HTTP {status}")
    if status == 0:
        return "The inbox is not reachable right now. Nothing was done."
    if status == 429:
        return f"Daily limit reached. {err}"
    if status == 403 and "approvals from Discord are off" in err:
        return "Approvals from Discord are switched off (homelab page, section Discord). Nothing was approved."
    if status == 403 and "switched off" in err:
        return "Discord is switched off on the homelab page. Nothing was done."
    if status == 403:
        return f"Not allowed: {err.removeprefix('refused: ')}"
    if status == 410:
        return err
    return f"That did not work ({status}): {err}"
