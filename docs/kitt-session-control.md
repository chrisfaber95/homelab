# Stop and resume Claude sessions (H-040)

The box backend stops and resumes Claude sessions of user `claude`, for Chris (kitt's Sessions tab) and for kitt's lookup
run (asked in chat). Code: `backend/.../sessions/SessionControl.java` (the rules), `bin/homelab-kitt-session` (the
signalling, run as `claude`), `door/KittDoor.java` (page routes), `door/ChatActions.java` + `ChatDoor.java` (the lookup's
actions). Sessions are read as in `docs/kitt-sessions.md`.

## Endpoints (kitt's door, prefix `/api`)

| Call | Does |
|---|---|
| `POST /api/sessions/<id>/stop` | Stops a live session: the Claude process and everything it started. `200 {"session", "stopped": true}` |
| `POST /api/sessions/<id>/resume` body `{"prompt": "..."}` | Resumes a finished or stopped session. A kitt run: `202`, continues as a new kitt run with a fresh 300 s limit; the prompt may be empty only if the run timed out or was stopped. Another `claude` session: `200`, `claude -p --resume <id>` in the session's own folder (permission mode auto), prompt on stdin (never a command line); it writes its session file, so it is live again in the sessions stream |

Refusals: `403` (identity, switch, or not a session of user `claude`), `404` unknown id, `409` (not running / still
running / no transcript / process not known yet), `400` (prompt missing or too long).

Lookup run (chat door, `POST /api/chat/action`, client `kitt-assist`, via `homelab-kitt-door`): `sessions` (the list),
`stop_session session=<id>`, `resume_session session=<id> prompt="..."`.

## Who may call it

- Chris: kitt's door (loopback, kitt's service account, Chris's login from the gate) and the client permission
  `control_sessions` (`config/clients.json`, on `kitt`). A request that fails the peer check is refused by the door and
  still audited (`who: unknown`).
- kitt's lookup run: client `kitt-assist` (token), permission `control_sessions`, and only while the switch "Kitt's
  lookup may act" (`kitt_assist_acts`) is on; off: refused, the session keeps running. No other chat client can.
- A lookup run can't stop itself: `homelab-kitt-assist` exports `KITT_ASSIST_SESSION`, `homelab-kitt-door` sends it as
  `caller` with `stop_session`, and the backend refuses when it equals the target ("a lookup run can't stop itself").
  A one-off run without a session id can't be named, so can't be stopped by anyone from the list.
- Only sessions of user `claude`: refused for anything found in the inbox's session folder, and for a process whose real
  owner (from `/proc`) is not `claude`, whatever the request or the file says. Inbox builds stay read-only.

## How the tree goes

The backend (`inbox-runner`) can't signal `claude`'s processes, so it runs
`sudo -n -u claude bin/homelab-kitt-session stop <pid> <procStart>` (one sudoers line, `scripts/21-inbox.sh`; override
the command with `SESSION_CMD`). The script checks the pid is still the session's process (start time = the session
file's `procStart`; a reused pid is not touched), takes the process, its descendants and the group or session it leads,
sends SIGTERM, after 2.5 s SIGKILL to what is left (and what it started since), and exits 0 only when nothing is left
(zombies count as gone): well within 5 s. A kitt run's record gets outcome `stopped` (`RunRecords.markOutcome`; a later
`finish` by the run's own end keeps `stopped`). An idea run has no session file: it is stopped through the idea control.

Discord: stopping an `interactive` session of `claude` posts a notification to the conversation ("The interactive Claude
session <id> in <folder> was stopped by <who>."), which the Discord bot relays. Background and headless sessions and kitt
runs post nothing.

## Audit

`<runner home>/session-control-audit.jsonl` (`/var/lib/homelab-inbox/`), one JSON line per call, refused ones included:
`{"at": "<ISO-8601 UTC>", "who": "chris|kitt-lookup|unknown", "action": "stop|resume", "session": "<id>", "result":
"ok|refused|failed", "user", "folder", "detail"}`. The prompt is never written.

## Why sudo refused a kill on 2026-12-14

Not verifiable from an inbox task (no journal access). The code explains it: the sudoers lines allowed `inbox-runner` to
run only `homelab-kitt-assist` and `homelab-kitt-idea` as `claude`, so `sudo kill` (or any other command) as `claude`
was refused by sudo, and a plain `kill` from `inbox-runner` on a `claude` process is `EPERM`. The lookup run itself runs
as `claude` and could signal, but a lookup stopping a process of a sibling tree got no path to the backend. This task adds
the one allowed command (`homelab-kitt-session`), so the refusal no longer applies. Chris can confirm with
`journalctl -u sudo`/`/var/log/auth.log` for that day.

## Tests

`SessionControlTest` (real fake processes through the real script: tree gone within 5 s checked with `ps`, a child that
ignores SIGTERM, a detached child, a reused pid, another user, no identity, switch off, self-stop, audit lines, Discord
interactive vs background, resume in the folder with the prompt and live again, Continue), `SessionControlDoorTest` (both
doors, permissions, door refusals audited).
