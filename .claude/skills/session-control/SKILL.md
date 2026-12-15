---
name: session-control
description: "Rules for stopping and resuming Claude sessions of user claude from the box backend (H-040): only claude's sessions, the whole process tree goes (no orphans, also at the 300 s lookup limit), confirmation in the UI, one audit line per action, which door identities may call it, and how to test it with fake processes. Use when building or changing a stop, resume, follow-up or Continue action, the lookup run's timeout, or their audit log."
---

# Session control

Written for brief H-040 (`kitt/briefs/H-040-kitt-shows-sessions.md` in the `product` repo). The brief is the source.
What it does not give (route, table and audit file names, how the process tree is found) is for the build to decide and
document, not for this skill to invent.

## Who may be controlled
- Only sessions that run as user `claude`, interactive ones included. A stop or resume request for a session of another
  user (e.g. `inbox`) is refused. Inbox build sessions have no Stop or follow-up controls at all.
- The check is on the backend, on the process's real owner, not on what the UI or the request says.
- A stop from kitt's own lookup must not stop the lookup run that is asking (open question in the brief; suggested: refuse).

## Who may call it
- Chris (his own devices through kitt) and kitt's lookup run, and the lookup run only while "Kitt's lookup may act" is on.
- A request without Chris's identity or kitt's lookup identity is refused. With the switch off, a stop asked in chat is
  refused and the session keeps running.

## Stop
- The Claude process and every process it started go: the whole tree, not only the pid in the session file. Nothing is
  left behind, also not after the lookup run's 300 s limit (`ASSIST_SECONDS`). The known cause: the timeout kills only
  the `sudo` wrapper, not the Claude process under it.
- After a confirmed Stop, no process of the session is left within 5 s (checked with `ps`).
- Check that a pid still is the same process (its start time matches the session file) before signalling it, so a reused
  pid is never killed.
- A stopped kitt run's record gets outcome "stopped"; a timed-out one "timed out".
- Find out why sudo refused a kill on 2026-12-14 and note it in the PR.

## Resume and follow-up
- A finished or stopped `claude` session resumes in its own folder with the prompt Chris typed; it shows as live again.
- A kitt run that timed out or was stopped has a one-tap Continue: it resumes with a fresh 300 s limit.
- The prompt is data for Claude, never a shell command line: pass it without a shell.

## UI
- Stop asks for confirmation naming the session and its folder, and does nothing on Cancel.

## Audit
- Every stop and resume, from the page or from kitt, writes one line: who, when, which session (and the action and its
  result). A refused request is logged too.
- No secrets and no prompt text in the line beyond what is needed to tell what happened.

## Tests
- Use fake processes (for example a small script that starts children, or a fake Claude), never a real Claude session.
- Cover: process tree gone within 5 s, a child that ignores the first signal, a reused pid, another user's session
  refused, missing identity refused, switch off refused, the 300 s limit with a fake clock, one audit line per action.
