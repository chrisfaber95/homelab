"""Running other programs. What goes wrong in one step of a sync or deploy is a StepError: it ends that step, not the
loop."""
import os
import subprocess


class StepError(Exception):
    pass


class NotInstalled(StepError):
    """The app has no systemd unit yet: worth another try later."""


def run(cmd, cwd=None, timeout=300, env=None):
    """The output, or a StepError with its last lines."""
    try:
        p = subprocess.run(cmd, cwd=cwd, capture_output=True, text=True, timeout=timeout,
                           env={**os.environ, "GIT_TERMINAL_PROMPT": "0", **(env or {})})
    except subprocess.TimeoutExpired:
        raise StepError(f"{cmd[0]} {cmd[1] if len(cmd) > 1 else ''}: na {timeout} s afgebroken")
    if p.returncode != 0:
        tail = " | ".join((p.stderr or p.stdout).strip().splitlines()[-3:])
        raise StepError(f"{' '.join(cmd[:3])} gaf exit {p.returncode}: {tail}")
    return p.stdout


class Git:
    def __init__(self, token_file):
        # git asks for the token when it needs it; it is never in a URL or a log.
        helper = ('!f() { test "$1" = get && echo username=x-access-token && '
                  f'echo "password=$(cat {token_file})"; }}; f')
        self._command = ["git", "-c", "credential.helper=", "-c", f"credential.helper={helper}"]

    def __call__(self, *args, cwd=None, timeout=120):
        return run([*self._command, *args], cwd=cwd, timeout=timeout)
