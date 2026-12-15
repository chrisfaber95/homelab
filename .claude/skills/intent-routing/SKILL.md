---
name: intent-routing
description: "Rules for choosing between kitt's quick answer, lookup run and idea run (H-038): what goes where, the model deciding with word patterns as hints, recorded English and Dutch test phrases per route, and handling a wrong guess. Use when changing the quick answer's system prompt or routing words, adding an intent or test phrases, or debugging a message that took the wrong route."
---

# Intent routing: quick answer, lookup run, idea run

Written for brief H-038 (`kitt/briefs/H-038-kitt-idea-mode.md` in the `product` repo). The brief is the source. What it does not give (the route's marker
word, how the choice is made, the phrase file) is for the build to decide and document, not for this skill to invent.

In this repo: the routing and the runs live here: `ClaudeVoiceAnswerer`, `bin/homelab-kitt-assist` and `runner/kitt-assist.md` as the existing lookup run, the Discord bot and the conversation store.

## Routes
- Quick answer: what the box notes already answer. Today Haiku answers, or says `LOOKUP` or `APPROVE <id>`
  (`ClaudeVoiceAnswerer`).
- Lookup run: requests to act, and factual box questions that need more than the notes (such as "why did the deploy
  fail?"). "Is everything green?" stays with the quick answer or the lookup.
- Idea run: open, creative or research questions, typed or spoken.
- "brainstorm", "think freely" and one Dutch equivalent of each are a strong hint for an idea run, given to the model in
  its prompt; the model decides and can overrule it ("don't brainstorm, just tell me ..."). They start an idea run on
  their own only when the model call fails. Brief H-038 said "always"; Chris changed this on 2026-12-15: the model
  decides, always, and fixed word patterns are hints (docs/kitt.md, "Routing").
- Factual box questions and requests to act never start an idea run.
- Home commands, approval and the other spoken intents keep their rules (skills `voice-intents`, `home-chat-intent`); a
  new route must not weaken the approval read-back.

## Also decided on the way in
- The named project (if any) and the named time: "new ideas for forge", "research for 5 minutes ...", "deep". "How could
  you improve yourself?" counts as naming kitt. See `idea-runs`.
- A second idea request while a run works gets an answer saying so; asking to stop it, from kitt or Discord, stops it.

## Test phrases
- Recorded phrases in English and Dutch for every route, kept in the repo next to the existing ones, typed and spoken
  (spoken ones as transcripts, with the model faked).
- Include the phrases of the brief: "think of something completely new", "how could you improve yourself?", "research for
  5 minutes what other AI assistants have and come with a plan", "new ideas for forge", "brainstorm", "think freely",
  "is everything green?", "why did the deploy fail?", "what did we decide about X last time?".
- Include near misses in both directions: a factual question with "new" or "idea" in it ("is there a new deploy?"), a
  request to act on an idea ("restart the service you suggested"), and an open question without any trigger word.
- A test with a fake model shows only that the box follows the model's choice. It does not show the model chooses well:
  say in the PR which phrases were checked against a real model and which were not.

## Wrong guess
The brief sets no rule for recovering from a wrong route. What holds:
- the two trigger words make an idea run very likely (a hint the model follows unless the message says otherwise), and
  kitt says which project it took or asks when unsure;
- kitt announces idea mode and its duration, so a wrong idea run is visible at once, and stop ends it with no result;
- a wrong route must never gain permissions: a message wrongly sent to the idea run can only read the web, and an open
  question wrongly sent to the lookup run does not change what the lookup may do.

Anything beyond that (for example offering the other route) is a choice to state in the PR, not to assume.
