---
name: result-followups
description: "Posting the outcome of work kitt started back into the conversation it came from (H-041): task done or failed, PR opened, CI green or red on any repo in config/repos.conf, each linked to its conversation, posted once, Discord gets results only, speaking under H-035's rules, and tests with a fake event feed. Use when building or changing result posts, the link between a task or PR and its conversation, CI watching, or what is spoken when work finishes."
---

# Result follow-ups

Written for brief H-041 (`kitt/briefs/H-041-kitt-works-like-the-terminal.md` in the `product` repo). The brief is the
source; when this skill and the brief disagree, the brief wins. Facts it does not give (event names, table and column
names, how a PR is tied to a conversation, how CI is polled) are for the build to decide and document, not for this
skill to invent. Speaking rules are in `proactive-speech` (H-035); the persona of the texts in `kitt-persona`; the
conversation in `conversation-sessions` and `chat-clients`.

In this repo: the inbox task events and change bus, the PR and CI poller, the announcer of H-035, the conversation store, the door and the Discord bot's relay.

## What gets posted
Without Chris asking, in the conversation the work came from:
- A task kitt started opens a PR: a line with the PR link.
- That task finishes or fails: its outcome.
- CI on a PR that kitt or its task opened finishes, green or red: the result, on any repo in `config/repos.conf`
  (test: a pixel-quest PR). Feasibility note of 2026-12-15: today CI is read only for brief tasks, task events only feed
  announcements, and results arriving after an answer are lost. Check the code before relying on this.
- Each result links back to its conversation, not to whichever one is current. Decide and document how the link is stored.

## Once
- Each result is posted once: not twice with several kitt tabs open, not after a backend restart. The "already posted"
  state lives on the box, with a stable id per result, like the announced-state record of `proactive-speech`.
- No polling in the browser: results reach kitt over the existing chat SSE stream (`live-updates`). Polling CI on the
  box is allowed only where GitHub offers no push: say why in a comment and in the PR.

## Where it goes
- Kitt shows it in the conversation. Discord gets results only (final answers, task, PR and CI results), never progress
  lines, and only scrubbed text from the conversation (`discord-bridge`).
- A status question sent while the task runs is answered while it still runs (the quick Haiku answer).

## Speaking
- Results are spoken only under H-035's rules: kitt open, the daily cap of 8, grouping within 2 minutes, quiet hours,
  the quiet control and the "Kitt speaks up" switch. A failed task or red CI is not "needs Chris now": it follows the cap
  and quiet hours and is always shown on screen. Progress lines are never spoken.
- Do not add a second announcer: use the one of H-035. When the browser blocks sound, show the text with "tap to hear".

## Tests
- A fake event feed (as H-035's): task done, task failed, PR opened, CI green, CI red; each gives exactly one post in the
  right conversation. Also: two tabs, restart, a PR from another conversation, a repo outside `repos.conf` ignored,
  Discord gets the result and no progress line, the speaking rules with a fake clock, test events never reach Discord or the cap.
- Never a real PR, real CI or real Claude.
