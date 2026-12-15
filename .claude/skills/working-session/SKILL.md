---
name: working-session
description: "Rules for kitt's working session (H-041): one long-lived claude process per conversation in stream-json mode, messages sent into a busy run, interrupt like Esc, one masked progress line per tool call over the chat SSE stream, no time limit, pause at Chris's Claude usage limit, the 'Kitt may run work' switch next to 'Kitt's lookup may act', the confirmation tap for merges on homelab and the data repo, plain failure messages, and tests with a fake claude process. Use when building or changing the lookup run, session handling, progress lines, interrupt, the two switches or the merge confirmation."
---

# Working session

Written for brief H-041 (`kitt/briefs/H-041-kitt-works-like-the-terminal.md` in the `product` repo). The brief is the
source; when this skill and the brief disagree, the brief wins. Facts it does not give (route, event and table names,
the stream-json handling, how the usage limit is detected, file names) are for the build to decide and document, not
for this skill to invent. Build after H-040: reuse its Sessions tab, Stop, follow-up and process-tree clean-up
(`session-control`, `box-sessions`), and H-037's one conversation (`conversation-sessions`). Do not rebuild them.

In this repo: the lookup run (`bin/homelab-kitt-assist`, `runner/kitt-assist.md`, `ClaudeVoiceAnswerer`), the conversation store, the chat SSE stream, the door, the Sessions tab of H-040 and the homelab page's Kitt section. `claude/CLAUDE.md` is edited in the same PR as the code.

## One session per conversation
- One `claude` process per conversation stays running between messages and takes Chris's messages as input. Two
  messages in one conversation have the same PID. The process runs as user `claude`, as H-040 expects.
- The session ends only when its conversation ends (45 quiet minutes or New conversation, H-037), on Stop, or at the
  usage limit. A run that is busy keeps its conversation alive: the quiet rule does not count a busy session as quiet.
- After the conversation ends no process is left (whole tree, H-040). The next message starts a new session.
- If the process exits for another reason (crash, box restart), the next message resumes the same Claude session with
  its earlier context. Closing every kitt tab does not stop a run; its answer shows when kitt is opened again.
- Every run is a live card on H-040's Sessions tab and H-040's Stop ends it.

## No time limit
- No overall or idle limit. The 300 s path (`ASSIST_SECONDS`) is replaced by this session. The PR says what is removed
  and what stays. No own daily cap: Chris's Claude usage limit is the cap.
- When the CLI reports the usage limit, the session pauses and the chat says so, with the time it can go on if the CLI
  gives one. It goes on only after Chris says so in chat; never by itself.

## Messages and interrupt
- A message sent while a run is busy shows in the chat at once and is answered by the same session, with no new process.
- An Interrupt control, shown only while a run is busy, stops the current step within 5 s, like Esc. After it, the
  session answers the next message. Interrupt is not Stop: Stop (H-040) ends the session.
- Discord has no interrupt. A Discord message sent while a run is busy is answered after that run finishes.

## Progress lines
- Every tool call is one line in the chat, within 5 s, with no reload. Lines come over the existing chat SSE stream
  (`GET /api/chat/stream`, `snapshot` then `update`; see `live-updates`): no timer and no repeated requests in the
  browser. Reconnect catches up from the snapshot.
- Every line is scrubbed with the repo's secret filter before it leaves the backend (as every conversation entry is).
  Test: a command with a token-like string shows masked.
- Voice speaks the final answer and never a progress line. Discord gets the final answer and results, no progress lines.
- Whether lines are collapsed by default is open: decide, document, and leave the usefulness to Chris.

## Manager first
- For a request that changes a repo, the first reply says whether kitt does it itself or starts an inbox task or
  subagent, and why. Kitt decides which; no fixed rule yet. A started task is answered with its task id within 30 s,
  and kitt stays free to talk while it runs.
- Simple status questions still get the quick Haiku answer and start no session process (`intent-routing`).

## The two switches
- "Kitt's lookup may act" gates what the session changes itself (commands, edits, restarts, merges). Off: it reads and
  answers and changes nothing.
- New switch "Kitt may run work" on the homelab page's Kitt section, on by default, read on every use, no restart. It
  gates starting inbox tasks and subagents. Off: a request for big work is refused with a short reason and no task starts.
- Follow how the existing switches are built (`docs/kitt.md`).

## Confirmation tap
- Merging a PR on homelab or on the data repo waits for a confirmation tap in kitt (or a typed "yes"); nothing merges
  on Cancel. Merges on the product repos need no tap. Nothing else gets a new tap.
- Update `claude/CLAUDE.md` in homelab in the same PR: kitt's merge exception names the tap for homelab and the data repo.

## Failures
- A run that ends without an answer (stopped, usage limit, error) gets one plain sentence in the chat saying why. No
  Java exception text reaches the chat.
- Errors are logged with their stack trace. Find the cause of the `ConcurrentModificationException`
  (`ClaudeVoiceAnswerer.java:187`, 2026-12-15) and fix it: no such exception in the backend log after a run is stopped mid-step.

## Tests
- A fake `claude` process (a script that speaks stream-json: tool calls, a long sleep, a usage-limit message, a crash),
  never a real session. A fake clock, never a real sleep, for 60 minutes and the 50-minute busy conversation.
- Cover: 6 minute request finishes; same PID across two messages; process gone at conversation end; resume after a
  crash; usage-limit pause and resume only on Chris's word; progress line within 5 s and masked; message mid-run;
  interrupt then next message; voice speaks no line; Discord without lines; both switches on and off; merge tap and
  Cancel; failure sentence without exception text; stack trace logged.
- Existing tests and `bin/homelab-voice-check` still pass. Nothing new listens beyond loopback.
- The criteria marked for Chris (feel, noise of the lines, kitt's own-or-delegate choice) are never marked met.
