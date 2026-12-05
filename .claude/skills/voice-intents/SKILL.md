---
name: voice-intents
description: "Rules for what a spoken turn in kitt does (H-033): the spoken intents (home, ask, status, approve), where each goes (local model or Claude), the voice-approval rails (own switch off by default, read back id and title, spoken yes, 30 s timeout) and the recorded English test phrases the build must pass. Use when building or changing how a voice transcript is routed, the spoken approval, or their tests."
---

# Voice intents: what a spoken turn does

Written for brief H-033 (`kitt/briefs/H-033-voice-mode.md` in the `product` repo) and its stack decision
(`kitt/research/stack-decision.md` there, "Voice mode (H-033)"). They are the source. Facts they do not give (model
names, prompt wording, config keys, endpoint names, the phrase file's format) are for the build to decide and
document, not for this skill to invent.

## Who does what
- The homelab backend runs each turn and its permissions. Kitt only adds the mic button, playback and mute; it does
  not decide what a transcript means.
- A turn is: one upload on release, speech-to-text in the voice service, then the transcript goes into the one
  conversation, marked as spoken, and is handled like a typed message except where this skill says otherwise.
- Discord shows the spoken transcript and the answer like any other message.

## The intents
- **Home**: a spoken home command is first read by the local model, exactly as for typed chat in H-019
  (`home-chat-intent`, `home-actions`). It is carried out, and the reply says what was done to which items.
  Example: "lights red".
- **Ask**: every other spoken request goes to Claude as text. Example: "what did the inbox do today?".
- **Status**: also goes to Claude as text; Claude answers using the box's status (health, running agents, what is
  waiting for Chris), approvals and private search. Example: "how's the box?".
- **Approve**: also goes to Claude as text, then follows the approval rails below. Example: "approve H-033".
- Only the transcript text goes to Claude, and only for non-home requests. Audio never does (`voice-audio`).
- Questions that only mention lights or briefs change nothing.
- When speech can't be understood (noise, silence, too short), kitt says so and nothing happens.

## Approving by voice: the rails
This is an exception, chosen by Chris, to H-016's rule that free text never approves (`chat-clients`). Keep it as
narrow as the brief says.
- "Approve by voice" has its own switch for kitt on the homelab page, **off by default**, and it takes effect
  without a restart.
- Switch off: kitt says approvals by voice are off, and nothing changes.
- Switch on: kitt reads back the brief's id and title and waits for a spoken answer.
- Only an answer recognised as yes approves, and only as plain "Approve & build". Never "without me".
- Anything else, or no answer within 30 seconds, cancels, and kitt says it cancelled.
- A voice approval is logged; its commit says "approved by voice from kitt by Chris"; ntfy is notified as for other
  approvals.
- Out of scope, so never build it: deny by voice, "build without me" by voice.
- The stack decision notes that a misheard approval is caught only by the read-back: never skip or shorten it.

## Test phrases (the build must pass a recorded set)
- A recorded set of English test phrases, kept in the repo and run by the tests, covers home commands, questions,
  status and approvals, each leading to the right result.
- It includes questions that only mention lights or briefs and must change nothing, and unintelligible input
  (noise, silence, too short) that must change nothing.
- Approval cases: switch off; switch on with "yes"; switch on with anything else; no answer within 30 s.
- English only for now. A later brief adds Dutch phrases; do not add Dutch voices or phrases here.

## Not in this brief
- A wake word, an always-on mic or hands-free conversation.
- Voice in Discord or on the homelab page.
- Fixed phrases for status instead of Claude: an open fallback that Chris decides on, not the build.
