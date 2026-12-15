# Kitt's working session (H-041)

One long-lived `claude` process per kitt conversation, in stream-json mode, answers kitt's lookups. It replaces the
lookup run of one `claude -p` per message and its 300 s limit (`ASSIST_SECONDS`).

Code: `backend/src/main/java/dev/homelab/inbox/work/` (`WorkingSessions`, `ProcessLauncher`, `WorkConfig`),
`bin/homelab-kitt-work` (started as `claude` through one sudoers line, `scripts/21-inbox.sh`), `ClaudeVoiceAnswerer`
(routing), `KittDoor` (the API). Tests: `WorkingSessionsTest` (a fake `claude`, `src/test/resources/work/fake-claude.py`,
and a fake clock) and `WorkRoutingTest`. Only with `core.effects=live`; in shadow the lookup stays a one-off run.

## Behaviour
- **One process per conversation.** The first lookup starts it (`--session-id`); it stays between messages (same PID),
  with no time limit. It ends when its conversation ends (45 quiet minutes, checked by `WorkingSessions.sweep()` every
  minute, or New conversation), on H-040's Stop, or when the backend stops. The whole tree goes (`killTree`). The next
  message starts a new process.
- **Busy conversations are not quiet.** While a session is busy or paused, `ConversationSessions` does not end the
  conversation (`busyWhen`).
- **Crash or box restart.** The next message starts `claude --resume <session>`, told what was said since it last
  heard. A session Claude no longer has (`No conversation found`) is replaced once, started from the whole conversation.
- **Messages mid-run** go into the same process (the quick Haiku answer is skipped); they are in the chat at once.
- **Interrupt** (like Esc) writes a stream-json `control_request` `interrupt`. The current step stops, the session stays,
  queued messages are dropped, and chat says "Interrupted." Interrupt is not Stop.
- **Progress.** Every `tool_use` event becomes one conversation entry: kind `notification`, ref `progress`, scrubbed
  (`ConversationStore.scrub`). `KittDoor` marks it `"progress": true`; it travels on the existing chat SSE stream like every
  entry. The Discord bot skips ref `progress`. The final answer is a separate `answer` entry (ref `work`). Both are
  stored, so a run goes on with no tab open and its answer is there when kitt opens.
- **Usage limit.** A rejected rate-limit event, or an error result that says "usage limit", pauses the session and the
  chat says so, with the reset time if the CLI gave one (`|<epoch>` or `resetsAt`). It goes on only after Chris says
  "go on" (or `continue`, `ga door`, ...) in chat or calls `POST /api/work/resume`; time passing does nothing.
- **Runs without an answer** (stopped, usage limit, error, crash) get one plain sentence in the chat. Errors are logged
  with their stack trace.
- **Sessions tab.** Each busy period is one run record (kind `lookup`, `limit_seconds` 0), a live card; H-040's Stop
  signals the process through its session file, and the run ends as "stopped".
- **The `ConcurrentModificationException`** (2026-12-15) was in `ProcessCommandRunner.killTree`: it added newly found
  descendants to the set it was streaming over. It iterates a copy now (`WorkingSessionsTest#killTreeSurvives...`).

## API (kitt's loopback door, the client `kitt`; capabilities as for chat)
| Call | Does |
|---|---|
| `POST /api/work/message` `{text, tab?}` | Same as `POST /api/conversation` with `kind: question`: stores the message and answers in the background; into the session when it is busy or paused. Returns `{entry}`. |
| `GET /api/work` | `{state: none\|idle\|busy\|paused, conversation, pid, session, resets_at}` (capability `read`) |
| `POST /api/work/interrupt` | 200 `{interrupted: true}`; 409 when nothing is busy (capability `ask`) |
| `POST /api/work/resume` `{tab?}` | 200 `{resumed: true}` after a pause; 409 when nothing is paused (capability `ask`) |

## Not in this task
The "Kitt may run work" switch, delegation, the merge tap, result posts, and Discord through the session belong to the
other H-041 tasks. Discord's questions stay a one-off `homelab-kitt-assist` run (`ClaudeVoiceAnswerer.answerOneOff`), which
gets the whole conversation in a throwaway session while a working process is open, so the two never share a session.
H-040's Continue still starts a one-off run.

## What of the `ASSIST_SECONDS` path is removed and what stays
Removed for kitt's own lookups: the 300 s bound, and the one-`claude -p`-per-message run (kitt's chat, voice and typed
questions no longer call `LiveClaude.assist`). Stays: `bin/homelab-kitt-assist`, `ASSIST_SECONDS`, `ASSIST_MODEL`, and the
SIGTERM/`killTree` clean-up, for Discord's one-off lookups, H-040's Continue and shadow mode, until the Discord task moves
them. `runner/kitt-assist.md` is the system prompt of both.
