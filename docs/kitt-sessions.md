# Sessions and jobs over SSE (H-040)

The box backend reads every Claude session on the box itself and streams it to kitt; it does not call claude-dashboard.
Code: `backend/.../sessions/Sessions.java` (the reader), `door/KittStreams.java` (the two streams), `door/KittDoor.java`
(the transcript route). All three calls are on kitt's door: loopback, kitt's service account, Chris's login from the gate,
and the client permission `read` (the same checks as every other kitt route, `docs/kitt.md`).

## Endpoints (prefix `/api`)

| Call | Answer |
|---|---|
| `GET /api/sessions/stream` | SSE. First `snapshot` with all sessions, then `update` frames |
| `GET /api/jobs/stream` | SSE. First `snapshot` with the jobs, then `update` frames |
| `GET /api/sessions/<id>/transcript` | `{"session": "<id>", "entries": [{"role", "time", "text"}, ...]}`; 404 if the session has no transcript |

### Frames

Every stream starts with `retry: 3000`, then:

- `event: snapshot`, `data:` the whole state, in the shape of the matching list route: `{"sessions": [ <session> ... ]}`
  or `{"jobs": [ <job card> ... ]}` (a job card is what `GET /api/jobs` returns per job). Sent on every (re)connect, and
  again whenever an item appears or disappears (a client replaces what it has).
- `event: update`, `data:` one item (a session or a job card) whose content changed. The client replaces the item with the
  same `id` (sessions) or `name` (jobs).
- `event: error`, then the stream closes, if the state can't be read. A comment line (`: keep-alive`) goes down every few
  seconds. The client reconnects with backoff and gets a fresh snapshot.

Timing: session files, run records and processes have no change feed, so while a sessions stream is open the backend reads
them once a second (nothing is read with no stream open): a run that starts, changes or ends shows within about 1 s (the
promise is 2 s). The jobs stream is driven by the change bus (job run, pause, resume, task state): the frame follows the
change at once.

### The session object

| Field | Meaning |
|---|---|
| `id` | the Claude session id (UUID); for a kitt run without one (an idea run) the run record's id |
| `source` | `kitt` (a kitt run), `claude` (any other session of user `claude`) or `inbox` |
| `user` | `claude` or `inbox` |
| `kind` | kitt runs: `lookup` or `idea`. Others: `interactive` (a session a person works in) or `background` (SDK, print or headless entrypoint). `null` for a finished session known only by its transcript |
| `mode` | `act` or `read`; kitt runs only, else null |
| `conversation` | kitt runs only: the id of the box conversation the run belongs to (a string such as `"12"`; `"kitt"` on records written before this was recorded; null for a one-off run), else null |
| `folder` | working directory; null for a kitt run without a session file |
| `started_at`, `ended_at` | ISO-8601 UTC; `ended_at` is null while live |
| `limit_seconds` | kitt runs only (300 for a lookup run) |
| `live` | passes the liveness check (below); a running kitt run is live while its record says `running` |
| `status` | live kitt run: `running`; other live sessions: Claude's own status (`busy`, `idle`); finished kitt run: `done`, `timed out`, `stopped`, `failed`; finished other: `finished` |
| `summary`, `prs` | kitt runs: the scrubbed summary (at most 300 characters) and the merged PR URLs; else null and `[]` |
| `transcript` | a transcript for this session id exists (always false for `inbox`) |
| `can_stop` | true only for a live session of user `claude` |
| `can_resume` | true only for a finished session of user `claude` that has a transcript. Always false for `inbox` (read-only) |

Order: live sessions first, then finished ones, newest first.

## Where the data comes from

- **Sessions of user `claude`**: `<claude home>/.claude/sessions/<pid>.json` (`KITT_ASSIST_HOME`, default `/home/claude`).
  Fields used: `pid`, `sessionId`, `cwd`, `startedAt` (ms), `procStart`, `kind`, `entrypoint`, `status`, `updatedAt`.
  The `<pid>.<hash>.key` files are never read.
- **Inbox sessions**: the copies in `/var/lib/inbox-sessions/sessions` (`INBOX_SESSIONS_DIR`; `scripts/21-inbox.sh`). Only
  live ones are listed; they have no transcript and no controls. `/var/lib/inbox/.claude/sessions` is not read (Claude
  Code chmods it to 0700).
- **Liveness**: the pid exists and `/proc/<pid>/stat` field 22 (start time) equals the file's `procStart`. A file whose
  process is gone is a finished session (user `claude`) or is dropped (inbox).
- **kitt runs**: the run records of `docs/kitt-runs.md` (kept 30 days). A session file with the same session id only adds
  the folder; the run is listed once, as `kitt`.
- **Finished sessions kitt did not start**: stale session files, and transcripts under `<claude home>/.claude/projects/*/`
  from the last 30 days (newest 100): folder and start from the first lines of the transcript, end time = the file's
  modification time.
- **Transcripts**: found by session id in `<claude home>/.claude/projects/*/<id>.jsonl`. Only an id in UUID form is looked
  up, so no path comes from the caller. The answer holds the last 1000 user/assistant/tool entries, each cut at 4000
  characters and scrubbed like chat answers (`ConversationStore.scrub`).

## Tests

`SessionsTest` (fake session files and pids, fake clock for the 30 days, run records, key files, transcripts, the inbox
read-only flags), `SessionsStreamTest` (snapshot then update frames within 2 s, an inbox session, jobs run/pause/resume,
read permission, the transcript route).

## Not here

Stop, resume and the Discord warning are separate H-040 tasks; `can_stop` and `can_resume` only say what is allowed.
