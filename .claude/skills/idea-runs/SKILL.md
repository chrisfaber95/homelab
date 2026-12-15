---
name: idea-runs
description: "Rules for kitt's idea mode run (H-038): what the idea run's prompt may and may not contain, web-only permissions, Claude Opus, the time budget, stop and one-at-a-time, delivery in kitt, voice and Discord, no private details in web searches, and tests with a fake model and a fake clock. Use when building or changing the idea run, its prompt, its runner script or permissions, its time budget, or how its result is delivered."
---

# Idea runs

Written for brief H-038 (`kitt/briefs/H-038-kitt-idea-mode.md` in the `product` repo). The brief is the source. What it does not give (script, unit, table
and route names, the prompt's wording, how a run is stopped) is for the build to decide and document, not for this skill
to invent.

In this repo: the routing and the runs live here: `ClaudeVoiceAnswerer`, `bin/homelab-kitt-assist` and `runner/kitt-assist.md` as the existing lookup run, the Discord bot and the conversation store.

## Why it exists
Kitt's answers kept returning to what Chris worked on last or what was already planned: every answer got the last 10
conversation summaries, box notes and private search results. The idea run starts without that anchor.

## The prompt
It must not have: health checks, tasks, draft briefs, private search results, earlier conversation summaries.

It must have:
- what Chris said in the question itself;
- the names of the current projects and, unless Chris named one, that no idea may be about them;
- when Chris names a project ("new ideas for forge"): that project's short description, and that it stays on it. "How
  could you improve yourself?" and "self-improve" count as naming kitt. The model decides which project, always: a small quick-model call,
  with the words' patterns only as hints and as the fallback when the call fails; kitt asks Chris when the model is
  unsure (Chris's choice, 2026-12-15; docs/kitt.md, "Which project"). The same holds for the route: trigger words are a
  hint to the quick answer's model, not an override;
- what is already planned or built (roadmap and brief titles) as "don't propose these";
- research on the web, and list many directions before working out a few;
- no private details (names, email addresses, secrets, private project content) in web searches.

## Permissions
- The run can search and read the web and nothing else: no shell, file writes, tasks, jobs, merges or home commands,
  also with "Kitt's lookup may act" on. It does not read that switch to widen anything.
- It is its own run: do not give it the lookup run's tools, and do not change what the lookup run may do (out of scope).
- A prompt test does not show what Claude loads by itself. `bin/homelab-kitt-assist` runs `claude -p` as `claude`, where
  a global `CLAUDE.md`, MCP servers (the private search among them) and memory are within reach, and it sets
  `KITT_ASSIST=1`, which allows merges. Check that none of these reach the idea run, and test the run's permissions.
- Model: Claude Opus (test).

## Time budget
- About 5 minutes by default. A time Chris names is passed on, up to 15 minutes; "deep" means 15.
- A run that reaches its limit delivers what it has, marked as cut short. Make sure what was found so far survives the
  stop: a run that only prints at the end delivers nothing when it is killed.
- No daily cap. When the Claude usage limit is hit, kitt says so and starts no run. A run that fails says why, in kitt.

## While it runs
- At the start kitt says it is going into idea mode and about how long it will take.
- Chris can keep chatting, and those messages are answered: the run must not block the conversation.
- One idea run at a time: a second request gets an answer saying one is already running.
- Chris can stop it from kitt and from Discord. After a stop no result is delivered, also not a partial one.

## Delivery
- `IdeaDelivery` listens on `IdeaRuns.onEnd` (`VoiceConfig`). Keep `IdeaDeliveryWiringTest` green: it is the only test
  that sees the two connected (they were not, until 2026-12-15).
- The full text arrives in the conversation. With voice on and outside quiet hours and mute, kitt speaks a short version.
- The result also goes to Discord, including when it is too long for one message and during quiet hours.
- A follow-up ("tell me more about the second one") is answered using the result.
- The end-of-conversation summary includes the ideas of a run in that conversation. No separate vault note per run.
- Scrub the result with the secret filter as other answers are (`ConversationStore.scrub`).

## Earlier summaries in normal answers
This changes the quick answer and the lookup too:
- a question that neither refers to an earlier conversation nor matches a saved summary gets no summaries in its prompt;
- "what did we decide about X last time?" still gets the matching ones, and the answer says it comes from an earlier
  conversation;
- a question on the subject of a saved summary, without "last time", gets that summary.

## Tests
- Fake model and fake clock: never a real Claude call, web search or sleep.
- Prompt: one assertion per line above, for the built prompt with and without a named project. Put recognisable fake
  health lines, tasks, drafts, search hits and summaries in the fakes, and assert none of them appear.
- Permissions: assert the allowed tools are only the web ones, with the act switch on and off.
- Time: default, a named time, above 15, "deep", and a run cut short on the fake clock.
- State: stop (nothing delivered), second run refused, usage limit, failed run, chat answered during a run, long Discord
  result, quiet hours and mute, follow-up, summary with a fake run.
- The brief's three "Only Chris can check" criteria (the ideas are new and not about current projects) stay unchecked:
  report them as such.

## Out of scope
Turning an idea into a brief or task, a vault note per run, a button for idea mode, ideas brought up unasked, changes to
what the lookup run may do.
