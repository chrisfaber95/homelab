# Kitt run records and the run limit (H-040)

Every kitt run (the lookup run, one Claude Code session per conversation in act or read mode, and the idea run; a
working-session run (H-041) has `limit_seconds` 0 = no limit, and a one-off lookup `ASSIST_SECONDS` = 300 s) leaves a record. `core/RunRecords.java` is the store; `LiveClaude.assist` and
`voice/LiveIdeaModel` write it. The sessions stream and the stop/resume work (later H-040 tasks) read it through the
same class.

## Record format

One JSON file per run: `<runner home>/kitt-runs/<id>.json` (`/var/lib/homelab-inbox/kitt-runs/`), written with a temp file
and an atomic move when the run starts and rewritten when it ends. Nothing is cached in memory, so a record is on disk at
once and survives a restart of the backend.

| Field | Meaning |
|---|---|
| `id` | UUID of the record |
| `sessionId` | the run's Claude session id (UUID); null for a one-off run or an idea run, which has none yet |
| `kind` | `lookup` or `idea` |
| `mode` | `act` or `read` (an idea run is `read`: web only) |
| `conversation` | id of the box conversation the run belongs to (`ConversationSessions` conversation id, as a string); null for a one-off run; `"kitt"` on older records |
| `startedAt`, `endedAt` | ISO-8601 UTC; `endedAt` is null while running. Duration = end minus start (`Run.durationSeconds()`) |
| `limitSeconds` | the run's limit (300 for a lookup run) |
| `outcome` | `running`, `done`, `timed out`, `stopped`, `failed` |
| `summary` | what the run did: its answer, scrubbed like chat answers, whitespace collapsed, at most 300 characters. For a run without an answer: its error text |
| `prs` | the GitHub PR URLs named in the answer (the lookup run reports the PRs it merged by link); no duplicates |
| `transcript` | whether a transcript `<claude home>/.claude/projects/*/<sessionId>.jsonl` existed when the run ended |

A run that ends with a Claude error or no answer is `failed`; one that hits the limit is `timed out`. `stopped` is only
ever set by the stop work through `markOutcome`. An idea run that its own budget or a stop interrupts reads `failed`
("interrupted") until that later work tells the cause. A run still `running` when the backend starts (it died with the
backend) is marked `failed` by `failInterrupted()`.

## Retention

A record whose run started more than 30 days ago is deleted; younger ones are kept. The check runs whenever the store is
read or a run starts, against the clock, so no timer is needed. A file that is not a valid record is ignored.

## Internal interface

`RunRecords`: `start(...)`, `finish(id, outcome, text)`, `markOutcome(id, outcome)`, `get(id)`, `list()` (newest first),
`failInterrupted()`. The sessions stream and its transcript route read it: `docs/kitt-sessions.md`.

## The 300 s limit leaves nothing behind

The backend (`inbox-runner`) starts `sudo -n -u claude homelab-kitt-assist ...`. It cannot signal processes of `claude`,
and the old timeout sent SIGTERM and then SIGKILL to the `sudo` process only; a SIGKILLed sudo cannot relay anything, so
Claude and its tool children went on running. Probable cause of the refused kill on 2026-12-14 (not verified on the box):
the sudoers lines allow only the two run scripts, so `sudo kill` on a `claude` process is refused, and a plain `kill` from
`inbox-runner` is `EPERM`.

Now two layers:

1. `bin/homelab-kitt-assist` and `bin/homelab-kitt-idea` no longer `exec` Claude. They start it in its own process group
   (`setsid`) and trap SIGTERM/INT/HUP: the trap sends SIGTERM to the whole group, after 2 s SIGKILL. sudo relays the
   backend's SIGTERM to the script, which runs as `claude` and may signal its own group.
2. `ProcessCommandRunner.killTree` lists the process tree before it signals, sends SIGTERM to the root, waits up to ten
   seconds for the tree to go and then SIGKILLs every process still alive (and their new children), and waits until `ps`
   no longer shows them. A process of another user that cannot be signalled is logged by pid.

Tests: `RunRecordsTest` (records, reload, 30 days), `ProcessTreeKillTest` (fake processes that start children, one that
ignores SIGTERM, a grandchild that holds stdout; checked with `ps`), `LiveEffectsTest` (a timed-out lookup is
`timed out`), `tests/test_kitt_assist.py` (SIGTERM to the script takes Claude and its child down).
