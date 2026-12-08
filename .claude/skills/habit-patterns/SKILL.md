---
name: habit-patterns
description: "The weekly habit pass of kitt (H-036): one Claude call a week over anonymised Home Assistant history and presence for the picked list only (neutral labels, someone/nobody home, weekday and time of day, mapping kept on the box), at most 3 proposals in the morning briefing, a proposal becomes a rule only after Chris's yes, a turned-down proposal never comes back, never a never-alone item, and the tests with fake history. Use for any task that touches reading Home Assistant history or presence, the weekly pass, its prompt, habit proposals in the briefing or their tests."
---

# Habit patterns: proposing rules from the home's history

Written for brief H-036 (`kitt/briefs/H-036-kitt-acts-and-learns.md` in the `product` repo). The brief is the source,
with this repo's docs (`docs/home.md`, `docs/home-assistant.md`, `docs/jobs.md`, `docs/router.md`). When this skill and
the brief disagree, the brief wins. Facts neither gives are open points for the build to decide and document: do not
invent them. The rules a proposal turns into run under `standing-permissions`; proposals appear in H-035's morning
briefing (`proactive-speech`); their wording follows `kitt-persona`.

## What is missing today

Feasibility note (2026-12-08, in the brief; check the code): `HaClient` reads states and areas and calls services; it
has no Home Assistant history (`/api/history`) and no presence (no person kind). Reading both is new (small). Add it to
`HaClient` behind the existing `HomeAssistant` interface, with the same token (`home-actions`: it lives only in
`/etc/homelab` and is never printed or logged). Reading presence must not make persons pickable or actionable: the
picked kinds stay as in `home-actions`.

## First-time setup: presence and "after dark"

- Which Home Assistant entities mean "Chris is home", and what "after dark" means (sunset or a set time), are set on
  the homelab page in a short first-time setup for kitt's own actions. Kitt works with these settings; it does not
  guess them.
- The weekly pass may propose a better presence entity or dark time. The setting changes only after Chris's yes.

## The weekly pass

- Once a week, one Claude call reads Home Assistant history and presence (who is home) for the picked list. A test
  counts the calls: one per week, none in between.
- The call runs on Chris's own Claude subscription on the box, never on the paid API (Chris: no API usage). Send it
  through the router's `claude` CLI backend (`docs/router.md`, `router-tiers`: no Claude API key is used or stored), not
  a new client. A test or check shows no API key is used.
- Run it on a schedule the box already has (`docs/jobs.md`, `job-delivery`) before building another scheduler.

## What is sent (only this)

- Only the picked list's items (their history) and presence go to Claude. Nothing else from Home Assistant: no other
  entities, no areas or devices not on the list, no token, no Home Assistant URL.
- A test checks what is sent, by inspecting the request the pass builds.

## Anonymised (Chris, 2026-12-08)

- Each item becomes a neutral label with only its kind ("light 3", "scene 1"): never its name, area or entity id.
- Presence is only "someone home" or "nobody home": never a person's name or location.
- Times are sent as weekday and time of day, never as calendar dates.
- The table that maps labels back to items stays on the box; it is never sent and never logged with the request.
- Claude's proposals come back in labels. The box maps them back to the real items before kitt shows them to Chris.
  A label that is not in the table is dropped, never guessed.
- A test checks that no name, area, entity id, person or date is in what is sent.
- Never-alone items (locks, alarms, climate) are not sent and never proposed, even if a later change makes them
  pickable (`standing-permissions`).
- Sending this to Claude is an exception to kitt's "nothing leaves the box", like chat, which Chris settled by having
  it anonymised. Do not widen it.

## Proposals

- The pass proposes at most 3 rules a week, in the next morning briefing (H-035). Validate the reply: anything that
  does not parse, names a label not in the mapping table, or names an action not in `home-actions` is dropped, never
  proposed.
- Each proposal is a trigger and an action, read out like a standing order (`standing-orders`), for example "Shall I
  turn on the hall light at 7:00 on weekdays?".
- A proposal becomes a rule only after Chris's yes (tap, or spoken yes under H-033's voice-approval switch,
  `voice-intents`). Without a yes nothing is stored and nothing runs.
- A proposal he turned down is not proposed again. Store turned-down proposals so the next pass can skip them.
- The briefing must still be spoken in under 60 s (`proactive-speech`, `kitt-persona`): keep proposals short.

## Tests

- Fake history "hall light on at 7:00 on 5 of 7 weekdays" produces that proposal.
- At most 3 proposals from history that would give more.
- A turned-down proposal is not proposed again; an unanswered one does not become a rule.
- Fake history with a lock, alarm or climate entity produces no proposal for it, and it is not in what is sent.
- One Claude call per week (counted); what is sent contains only picked items and presence; no API key is used.
- What is sent contains no item name, area, entity id, person's name or location, or calendar date; only labels,
  "someone home"/"nobody home", weekday and time of day.
- A proposal in labels is mapped back to the real item before it is shown; an unknown label is dropped.
- A proposed better presence entity or dark time changes the setting only after a yes.
- Use fake history and a fake Claude reply; no test calls Home Assistant or Claude for real.

## Open points for the build to decide and document

How much history the pass reads (the brief says weekly, not how far
back), the day and time of the pass, the store for turned-down proposals, and the prompt.

## Only Chris can check

Whether the habit proposals make sense for his home. Never mark it met.
