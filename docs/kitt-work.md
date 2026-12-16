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
| `GET /api/chat/stream` | The run state is pushed here too, so kitt never polls `GET /api/work`: the `snapshot` has `working: {state, busy, paused, resets_at}` and every change sends `update {working}` (`WorkingSessions.onChange`, `KittStreams.workChanged`). No `working` key: working sessions are not wired. |
| `POST /api/work/interrupt` | 200 `{interrupted: true}`; 409 when nothing is busy (capability `ask`) |
| `POST /api/work/resume` `{tab?}` | 200 `{resumed: true}` after a pause; 409 when nothing is paused (capability `ask`) |

## Delegation, switches and merge confirmation (H-041)
- **Switches.** "Kitt's lookup may act" (`kitt_assist_acts`) gates what the session changes itself. "Kitt may run work"
  (`kitt_run_work`, kitt card of the homelab page, on by default) gates `homelab-kitt-door task` (the door answers 403 and
  starts nothing; `ConversationStore.switchedOff` for `kitt-assist` + `start_task`) and subagents (`bin/homelab-kitt-work`
  gets `nowork` as 5th argument and passes `--disallowedTools Agent Task`). The prompt of every message repeats the state.
- **Delegation.** Kitt chooses per request. `ClaudeVoiceAnswerer.delegationRules()` tells the session to say in its first reply
  whether it changes a repo itself or hands it off and why, to reply with the task id within 30 s (the door returns it at once),
  and to stay free: a status question is answered from `homelab-kitt-door state` (the session is busy only while it works).
- **Where the link is stored.** PostgreSQL table `work_links` (migration `V2__work_links.sql`): `kind` `task` with `ref` the task
  id, or `kind` `pr` with `ref` `<owner>/<repo>#<n>`, plus the `conversation` id (`ConversationSessions`). A task started by
  the session is linked by `ChatActions.startTask` for the client `kitt-assist`; a PR the session opened itself with
  `homelab-kitt-door link_pr`; a PR of a started task follows its task (`tasks.pr_number`).
  `WorkGate.conversationOfTask` and `conversationOfPr` are what the result posts of the next task read.
- **Merge confirmation.** `homelab-kitt-door merge repo=<owner/repo> pr=<n>` (door action `merge`, permission `merge` of
  `kitt-assist`, refused while "may act" is off). Product repos merge at once. Homelab (`chrisfaber95/homelab`) and the data repo
  (`DATA_REPO`) get a row in `merge_confirmations` (`pending`) and a chat entry; nothing merges. `bin/homelab-kitt-gh` is the
  `gh` the session sees: `gh pr merge` and the merge endpoint of `gh api` go through the door instead (a guard, not a sandbox).
  - The pending confirmation is on the chat stream as an `approval_request` entry with ref `merge:<id>` and a `merge` object
    `{id, repo, pr, conversation, status}` (status `pending`, `confirmed`, `cancelled`, `failed`); the entry that follows
    ("Merged ..." or "Cancelled ...") has the same ref. `GET /api/merges` lists the pending ones.
  - `POST /api/merges/{id}/confirm` merges the PR (once); `POST /api/merges/{id}/cancel` merges nothing. Both need the kitt
    capability `approvals` (permission `approve`), 404 for an unknown id, 409 when it was already decided.
  - A typed "yes" (or "ja") in kitt confirms the newest pending merge of the current conversation (`WorkGate.typedYes`).
  - Tests: `WorkGateTest`, `DelegationPromptTest`.

## Discord (H-041)
Discord's questions go through the same session (`ClaudeVoiceAnswerer.answerDiscord`, `ChatActions.ask`): the final answer
only, no progress lines, no interrupt, and a message while a run is busy waits in `WorkingSessions.sendQueued`'s queue and
is sent after that run ends (never injected). Details: `docs/discord.md`. Tests: `WorkingSessionsTest` (fake claude),
`WorkRoutingTest`, `tests/test_discord_bot.py`.

## Not in this task
The kitt frontend for the confirmation belongs to another H-041 task (result posts are
described in `docs/announcer.md`, "Results of work kitt started"). H-040's Continue still starts a one-off run.

## What of the `ASSIST_SECONDS` path is removed and what stays
Removed for kitt's own lookups: the 300 s bound, and the one-`claude -p`-per-message run (kitt's chat, voice and typed
questions no longer call `LiveClaude.assist`). Stays: `bin/homelab-kitt-assist`, `ASSIST_SECONDS`, `ASSIST_MODEL`, and the
SIGTERM/`killTree` clean-up, for H-040's Continue and shadow mode (Discord now uses the working session). `runner/kitt-assist.md` is the system prompt of both.
