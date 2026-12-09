---
name: conversation-sessions
description: "Rules for kitt's continued conversation (H-037): one shared box conversation, Claude resumed in the same session for the lookup run, the whole conversation as context for the quick answer, the idle rule (45 minutes, editable), summarise-then-start-new into the second brain inbox, the New conversation control, and tests with a fake clock. Use when building or changing how kitt or Discord messages are answered with earlier context, session handling in ClaudeVoiceAnswerer or bin/homelab-kitt-assist, the idle rule, or the summary."
---

# Conversation sessions

Written for brief H-037 (`kitt/briefs/H-037-kitt-converses-and-always-speaks.md` in the `product` repo). The brief
and this repo's docs (`docs/conversation.md`, `docs/kitt.md` in homelab) are the source. Facts they do not give
(table and column names, the exact summary prompt, the note's file name, API routes) are for the build to decide and
document, not for this skill to invent.

In this repo: the conversation store, `ClaudeVoiceAnswerer`, `bin/homelab-kitt-assist`, the Discord bot and the homelab page's Kitt section.

## One conversation
- Kitt and Discord continue the box's one shared conversation (H-016). A follow-up in either sees the earlier messages
  of both. Neither client keeps history of its own.
- Today every message is a fresh ask: the quick answer (`ClaudeVoiceAnswerer`, Haiku, no tools) and the lookup run
  (`bin/homelab-kitt-assist`, a new `claude -p` each time). After this brief neither is fresh.
- Claude sees everything said since the conversation started. Nothing is cut to a window.

## Quick answer and lookup run
- Quick answer: put the conversation so far in the prompt. Test: "and the other one?" after a first question is
  answered correctly.
- Lookup run: resume the same Claude session for every message of the conversation, not a new one. Record which
  session each message used; test that two consecutive lookups use the same session, and that the first message of a
  new conversation uses a new one.
- Keep the existing limits and rules of the run (`ASSIST_SECONDS`, act or read mode, scrubbing of the answer). Resuming
  changes none of them.

## A conversation has a start
- Each conversation has a start time. Kitt shows which one is current, so Chris can see a fresh one began.
- The old conversation stays readable in kitt after a new one starts.

## New conversation
- A "New conversation" control in kitt and a command in Discord start a fresh conversation. The next message has no
  earlier context (test it: a fact from before is not known).

## Idle rule
- After 45 minutes without a message (default), the next message starts a fresh conversation. The value is editable in
  the homelab page's Kitt section and read on every message, so a change needs no restart.
- Test with a fake clock (an injected clock, never a real sleep): at 44 minutes the conversation continues, at 45 it
  starts a new one.

## Summary on idle end
- When an idle conversation ends, Claude summarises it once. The summary is written as one note in the second brain's
  `raw/inbox/`, the same path the `/ingest` skill uses, with the conversation's date.
- The text is scrubbed with the secret filter before it is written (`ConversationStore.scrub` / `config.SECRET_RE`).
  Test: a conversation holding a token-like string gives a note without it.
- Kitt never edits any other part of the vault and never reads it for the summary.
- If the inbox cannot be written (no access, or the write fails): keep the summary in the box's own store, log the
  failure, and still start the fresh conversation. Test this path.
- Vault access is an open question in the brief. Check whether the kitt service account can write to `raw/inbox/`. If
  the rule in the global CLAUDE.md or the permissions would have to change, stop at the fallback and report it; never
  widen access yourself.
- The PR reports the effect of the idle rule on Claude usage.
