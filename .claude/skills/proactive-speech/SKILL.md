---
name: proactive-speech
description: "When kitt speaks up by itself (H-035): event kinds and their priority, grouping bursts, the daily cap, quiet hours, never announcing twice, kitt open versus Discord, the master switch, one-tap offers, the morning briefing, and testing with a fake event feed. Use for any task that adds or changes events, announcements, the greeting on open, the morning briefing, offers, the quiet control or the Kitt speaks up switch."
---

# Proactive speech: when kitt speaks first

Written for brief H-035 (`kitt/briefs/H-035-kitt-speaks-first.md` in the `product` repo). The brief is the source, with
this repo's docs: `docs/kitt.md` (door, streams, gate), `docs/voice.md` (speaking, voice setting), `docs/conversation.md`,
`docs/discord.md`, `docs/jobs.md`. When this skill and the brief disagree, the brief wins. Facts neither gives are open
points for the build to decide and document (listed at the end): do not invent them. The character of every text is in
the `kitt-persona` skill.

## What the brief fixes

Event kinds, each learned by kitt within 60 s of happening on the box, each producing exactly one announcement:

1. PR merged (any repo in `config/repos.conf`; forge's repos only if the box sees them)
2. inbox task or build done
3. inbox task or build failed
4. deploy succeeded
5. deploy failed
6. health check turned red
7. health check back to green
8. brief waiting for approval
9. scheduled job failed

Per the brief's feasibility note (2026-12-08): task, run, brief and job changes are already signals on the backend's
change bus; PR merged, deploy and health exist only as state or ntfy and need new event kinds; unprompted speech needs
a new way to speak outside a voice turn. Check the code before relying on this.

## Priority and what counts as "needs Chris"

The brief gives two classes and does not name a numeric priority scale:

- **Needs Chris now**: only a health check that turned red (Chris's decision of 2026-12-08, in the brief). Not
  counted towards the daily cap, spoken in quiet hours, and spoken through the quiet control.
- Failed deploys, failed tasks or builds, failed jobs and a waiting brief are **not** "needs Chris now": they follow
  the cap, quiet hours and the quiet control like everything else, and are always shown on screen.
- **Ordinary**: everything else.
- The greeting and the briefing are outside the cap too.

## Grouping

- Events within 2 minutes of each other become one announcement ("grouped by kind" in the text), one message on Discord.
- Decide and document how the window works (from the first event, or sliding) and what a group containing a failure
  does: it must still be treated as needing Chris and must not be softened by the group's good news.

## Never twice

- No event is announced twice: not after a reload, not with several kitt tabs open. So the "already announced" state
  lives on the box (backend), not in the browser. Give each event a stable id and record that it was announced and
  where (kitt or Discord).
- The greeting leaves out what kitt already announced while it was open, so the same record feeds it.
- The place and format of that record is for the build to decide and document. Use what the repo already has (the
  inbox's database and the conversation entry id as cursor: `docs/conversation.md`) before adding anything.

## Live announcements, caps and quiet

- With kitt open, every listed event is shown in the conversation and spoken when voice is on (`voice:enabled` in
  `docs/voice.md`).
- Daily cap on **spoken** announcements: 8. A red health check, the greeting and the briefing do not count. Above the
  cap an announcement only appears on screen.
- Quiet hours: 23:00 to 07:00 by default, editable. In them only a red health check is spoken; the rest
  appears on screen only.
- A "quiet" control in kitt silences spoken announcements for 1 hour or until tomorrow, except a red health check, and a test shows it holds.
- Anything not spoken is still shown on screen. "Appears on screen" means a conversation entry, as everything else.
- Where the day starts for the cap and where the cap and quiet hours live (settings stored like the voice settings in
  the inbox `kv` table, an editable setting on the homelab page's kitt section, config) is for the build to decide.
  Settings are read on every use, no restart, like the voice settings.

## Kitt open versus Discord

- If a kitt tab is open, the announcement goes to kitt and Discord does not get it. If no tab is open, the same
  announcement goes to Discord, one message per group, with a link that opens it in kitt.
- "Open" means a connected kitt stream: `GET /api/clients/kitt` reports the number of open kitt streams (`streams`) and
  the journal logs open/close (`docs/kitt.md`, "Live streams"). Streams close within 10 s of a tab closing (the next
  heartbeat), so decide what happens at the edge, and document it.
- The Discord bot posts every conversation entry (brief, open questions). Keeping it from posting announcements kitt
  already showed needs a filter on the relay: put it where `Bot.relay_once` and `docs/discord.md` describe the relay
  (never a second path that bypasses the conversation: the bot only sends scrubbed text from the conversation, see
  `discord-bridge`).
- Announcement text is scrubbed like every conversation entry before it leaves the box.
- Push, not polling: kitt receives announcements over its existing chat stream (`GET /api/chat/stream`, `snapshot` then
  `update` events; reconnect with backoff, the snapshot catches up; `docs/kitt.md`, `live-updates`). Do not add a
  timer in the browser. Voice progress uses `event: voice` on that stream (`docs/voice.md`); the stream's event names
  for announcements are for the build to decide.

## Speaking outside a voice turn

- Spoken announcements use the speech service (`/v1/speak`, loopback, `docs/voice.md`) and kitt's voice for the
  language picked by the language picker: Alan (`en_GB-alan-medium`) for English and the added nl_NL voice for Dutch,
  unless Chris picks another in the voice picker, which offers a choice per language. The same voice every time.
- The backend makes the audio and kitt plays it, as for a voice turn. Audio stays in memory (`voice-audio`).
- When the browser blocks sound without a tap (Chrome's autoplay rules), kitt shows the text with a "tap to hear"
  control instead of failing silently, and a test uses those rules. Never lose the text.
- When voice is off or kitt's switch is off, nothing is spoken.

## Greeting on open

- After at least 30 minutes away, or for the first time that day, the greeting is on screen and spoken (voice on)
  within 5 s, with what changed since his last visit, grouped by kind. Nothing changed: one short line.
- What counts as "last visit" (the box's record of when kitt last had a stream open) is for the build to decide.
- If the morning briefing went to Discord, the greeting plays it the first time Chris opens kitt that day, once.
- No Claude call for the greeting.

## Morning briefing

- At a set time every day (07:30 by default, editable): what happened overnight, what waits for Chris, health and
  forge's progress. Spoken under 60 s. Goes to kitt if a tab is open, otherwise to Discord.
- A daily job exists (`docs/jobs.md`, `deliver: conversation`; `job-delivery` skill): check whether the briefing fits
  that mechanism before building another scheduler. The brief says "a daily job already exists (small)".
- At most **one Claude call a day** for the briefing; announcements and the greeting use none (templates or the local
  model). A test counts the calls.
- Whether forge's progress comes from the poller's repo list or its status page is an open question in the brief: check
  whether the box sees forge's PR merges; if not, use forge's status page.

## Offers (one tap)

| Event | Offer | What it does |
|---|---|---|
| inbox task or build failed | "retry" | the existing retry |
| brief waiting | "open it" | opens the existing approval, with its existing confirm |
| deploy failed | "prepare a revert PR" | starts an inbox task |

- An offer runs only after a tap or a spoken yes. A spoken yes follows H-033's voice-approval switch and rules
  (`voice-intents`): the switch is off by default, and while it is off offers take a tap only. Nothing runs without that
  confirm, and an offer never approves a brief by itself: "open it" leads to the existing approval and its own confirm.
- Kitt's permissions apply (`config/clients.json`, `docs/kitt.md`): an offer the kitt client may not do is not shown as
  available. Do not add door routes beyond what is needed, and no route for merges, SSH keys or memory edits.
- No "without me" by voice.

## Master switch

- A switch "Kitt speaks up" on the homelab page's kitt section, on by default after the build. Off: no announcement,
  greeting or briefing is sent anywhere (kitt, Discord or elsewhere). It takes effect without a restart, like the other
  switches. Follow how the existing switches are built (`docs/voice.md`, "On the homelab page").

## Testing

- A fake event feed (the brief demands one): drive each of the nine kinds through it and assert exactly one
  announcement each. Also: grouping within 2 minutes; not twice across reload and two tabs; the cap of 8 and what is
  exempt; quiet hours and the quiet control (with an injectable clock); kitt open versus Discord; the switch off; the
  greeting leaving out what was announced; the nothing-changed line; the briefing's Claude-call count and its length;
  each offer needs the confirm.
- Playwright for the autoplay case (tap to hear) and the four face states, for the look see the `kitt-palette` skill in the kitt repo
  (scanner bar, KITT palette).
- After every deploy a check sends a fake event and sees it arrive on kitt's stream (the brief's criterion; the
  voice check of H-034 in `docs/voice.md`, "Deployed check", is the precedent), and that H-034's check still passes.
- Fake events are marked as test events and never reach Discord or the daily cap, so a deploy check does not wake Chris.
  (How they are marked is for the build.) Check that this holds.

## Success is "not annoying"

Chris's measure after a week: he has not muted kitt and on a normal day it speaks up only a handful of times. When in
doubt between speaking and staying on screen, stay on screen. This is a criterion only Chris can check: never mark it
met.

## Open points for the build to decide and document

Where the announced-state record lives, the stream event names, the group window mechanics, where the settings live,
how test events are marked, and which nl_NL Piper voice becomes the Dutch default (the build plays the candidates).
Decided by Chris on 2026-12-08: only a red health check needs Chris now; English voice Alan; formal "u" in Dutch;
forge's progress comes from forge's own status (its repos aren't in `repos.conf`, and the inbox only follows its own
tasks' PRs).

## Out of scope

Acting on home things by itself, standing orders and learning what to automate (H-036); a speaker at home, wake word
or hands-free conversation; presence and Home Assistant history; recalling memory in the greeting; new voices, cloning
or imitating voices, film clips, voice speed; a per-event-kind settings panel.
