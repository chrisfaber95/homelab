"""What the CI runs of a commit mean (HL-8). backend/.../ci/CiRules.java is the same rule in Java; both run every case of
tests/ci_cases.json, so change them together."""

TIMEOUT = 30 * 60  # CI that hasn't finished this long after the commit counts as "timeout"
FINE = ("success", "neutral", "skipped")


def judge(runs, has_workflows, age):
    """(state, the run that decided or None) for GitHub's runs of one commit, `age` seconds after it was made:
      green      every run ended fine
      none       no runs, and the repo has no workflow
      pending    a run is busy, or none has started yet
      red        a run ended badly; it can't get better, so this doesn't wait for the others
      cancelled  a run was cancelled and none is bad or busy: nobody judged the code
      timeout    still pending after TIMEOUT"""
    ended = [run for run in runs if run.get("status") == "completed"]
    red = next((run for run in ended if run.get("conclusion") not in (*FINE, "cancelled")), None)
    if red:
        return "red", red
    if not runs and not has_workflows:
        return "none", None
    busy = next((run for run in runs if run.get("status") != "completed"), None)
    if busy or not runs:
        return ("timeout" if age > TIMEOUT else "pending"), busy
    cancelled = next((run for run in ended if run.get("conclusion") == "cancelled"), None)
    return ("cancelled", cancelled) if cancelled else ("green", None)
