---
name: pantry-stock
description: "Rules for kitt's stock list of what is at home (H-039): typed or spoken corrections, ticked shopping items added, a cooked dinner's ingredients removed, units and amounts kept loosely, what a skipped dinner does, and the evening 'Did you make the ...?' question. Use when building or changing the stock list, its chat intents, the shopping card ticking or the cooked-or-not flow."
---

# Pantry stock

Written for brief H-039 (`kitt/briefs/H-039-weekly-dinner-planner.md` in the `product` repo). The brief is the source.
What it does not give (storage, table and route names, the unit list, the times) is for the build to decide and
document, not for this skill to invent. Open in the brief: how "the rice is gone" differs from "less rice"; this skill's
build decides how far amounts go, and documents it.

## Changing the list
- Chris types or says what is at home ("I have eggs, rice and two leeks"): the items are added and kitt replies with the updated list.
- "The rice is gone" removes that item and kitt confirms the change.
- Kitt's page shows the current list, with an amount per item where one was given. Amounts are kept loosely.
- Typed and spoken messages go through the same conversation and intent path as other chat (see `intent-routing` and
  `voice-intents`); a stock change must not be mistaken for a home action.

## Shopping ticks
- Ticking an item on the shopping card adds it to the stock list; unticking takes it off again.
- Ticking happens on the card only. In Discord the list is read-only.

## Cooked or not
- On the evening of each planned dinner, at the set time (proposal: 20:00), kitt asks "Did you make the <dish>?" on the
  page and in Discord. Never on Friday or on a free day.
- "Yes", by voice, chat or Discord: that dinner's ingredients come off the stock list, in the amounts planned.
- "No": the stock list stays as it is and the dinner shows as skipped on the plan card. What a skipped dinner does next
  (proposal: dropped, its dish stays available for later plans) is open in the brief.
- The question is timed speech like the morning briefing (see `proactive-speech`), and the spoken answer must reach the planner.

## Tests (fake clock, fake stock)
- Add, remove and amount messages in English and Dutch; the reply shows the updated list.
- Tick and untick change the stock; a cooked "yes" removes exactly the planned amounts; "no" changes nothing and marks the dinner skipped.
- No evening question on Friday or free days.
