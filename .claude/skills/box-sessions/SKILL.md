---
name: box-sessions
description: "Where Claude sessions live on the box (H-040): ~/.claude/sessions/<pid>.json of claude and the inbox's copied session files, their fields and the liveness check, finding a transcript by session id, kitt's run records (kept 30 days) and the snapshot-then-update SSE frames for sessions and jobs. Use when building or changing kitt's Sessions or Jobs tab, the box backend's session reading, run records or their SSE stream."
---

# Box sessions

Written for brief H-040 (`kitt/briefs/H-040-kitt-shows-sessions.md` in the `product` repo). The brief is the source.
The box backend reads sessions itself; it does not call claude-dashboard. What the brief does not give (route names,
frame names, record storage) is for the build to decide and document.

## Where sessions live
- `claude`: `~/.claude/sessions/<pid>.json`. Fields seen there: `pid`, `sessionId`, `cwd`, `startedAt`, `procStart`,
  `kind`, `entrypoint`, `name`, `status`, `updatedAt`, `version`. Check a real file before relying on a field.
- Never read the `<pid>.<hash>.key` files in that folder.
- `inbox`: the inbox's session files are copied as `inbox` into `/var/lib/inbox-sessions/sessions` (group `claude`;
  `scripts/21-inbox.sh`, `docs/projects.md`). Read-only, marked as inbox, no transcript, no controls.
- Do not read `/var/lib/inbox/.claude/sessions` directly: Claude Code chmods it to 0700 on every start.

## Live or finished
- A session is live when its pid exists and is the same process as the file says (start time matches `procStart`),
  not only when the file exists. A file can outlive its process.
- Cards: kind (interactive or background), folder, start, elapsed. kitt's own runs are marked apart and show kind
  (lookup or idea), mode (act or read), conversation, elapsed against the limit and status.

## Transcripts
- Find a transcript by session id; the link opens it in kitt. Only sessions that have a transcript get the link.
  Never expose a path outside what kitt serves, and scrub secrets as kitt does for answers.

## kitt's run records
- One record per finished kitt run: outcome (done, timed out, stopped, failed), start, end, duration, mode,
  conversation, a short summary, merged PRs as links.
- They survive a restart of the box backend and are removed after 30 days; younger ones are kept.
- Other finished sessions: folder, end time, transcript link, listed under Recent.

## Live updates (SSE)
- Sessions and Jobs both come over SSE; no polling on the Agents page (`live-updates` skill, and the SSE setup the repo
  already has).
- On every (re)connect the first frame is a full snapshot, then updates. The client reconnects with backoff.
- A started run shows within 2 s, an ended session leaves the live list within 2 s, a job that is run, paused or
  resumed changes within 2 s, all without a reload.

## Tests
- Fake session files and fake pids, a fake clock for the 30 days, a restart of the backend between write and read.
