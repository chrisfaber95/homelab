# Dinner plan (H-039)

The weekly dinner plan for kitt: four dinners for one person, built from the stock list, the dish history and Chris's
dish marks. The first parts of this page are the generator, its rules and the marks; "The weekly flow" at the end is the Sunday job,
approve, swap and the shopping list. "The evening question" at the end is the cooked-or-not job.

Code: `backend/src/main/java/dev/homelab/inbox/meal/` (`MealPlanner`, `PlanRules`, `Plan`, `DishMarks`, `PlanHistory`,
`MealMarksChat`, `MealModel`, `MealConfig`; the flow: `PlanFlow`, `PlanJob`, `PlanChat`). Tests: `MealPlannerTest`, `MealMarksChatTest`,
`door/MealMarksDoorTest`, `PlanFlowTest`, `door/MealPlanDoorTest`.

## Plan format

`Plan.toMap()` is the plan for kitt's page (all seven days, Monday first):

```json
{"week_start": "2026-12-21",
 "days": [
  {"day": "Monday", "date": "2026-12-21", "kind": "dinner", "dinner": {
     "name": "Shakshuka",
     "ingredients": [
       {"name": "eggs", "amount": 2.0, "unit": null, "text": "2 eggs", "status": "at home"},
       {"name": "tomatoes", "amount": 400.0, "unit": "g", "text": "400 g tomatoes", "status": "to buy"}],
     "steps": ["...", "...", "...", "..."]}},
  {"day": "Tuesday", "date": "2026-12-22", "kind": "free"},
  {"day": "Friday", "date": "2026-12-25", "kind": "takeaway", "label": "takeaway"}],
 "big_shop": false, "big_shop_text": null, "items_to_buy": 6}
```

- `kind` is `dinner` (exactly 4 days), `takeaway` (always Friday) or `free` (the two other days).
- Amounts are for one person. Weights and volumes are in `g` and `ml` (`kg`, `l`, `cl`, `dl` from the model are converted),
  other units as said (`unit` null for things you count).
- `status` is `at home` or `to buy`, set by the code (below), never taken from the model.
- `items_to_buy` is the number of different ingredients with status `to buy` over the 4 dinners.
- `big_shop` is true, and `big_shop_text` is `"big shop this week"`, when the stock list held 3 items or fewer at planning time
  (an empty list included). The plan still has 4 dinners.

In Java the plan is `Plan(monday, dinners, bigShop)`; a `Dinner` is `(day, name, ingredients, steps)`.

## Inputs

- **Stock list**: `Stock.list()` (`docs/stock.md`), read when the plan is made.
- **Dish history**: `PlanHistory`, key `meal:history` in `kv`: one entry per week, `record(monday, dishes)`. The weeks that count
  for a plan are the 3 Mondays before it. The task that approves a plan has to call `record` with its 4 dishes: until it
  does, nothing is in the history and nothing is excluded by the 3-week rule.
- **Dish marks**: `DishMarks`, key `meal:marks` in `kv`: a dish is `favourite` or `never`, one mark per dish (a later mark
  replaces the earlier). Names are compared in lower case without punctuation.
- **Model**: `MealModel`, by default the box's `RouteClaude` (Claude without tools, the way the router and kitt's answers
  run). The prompt names the week, the stock, the dishes to leave out and, when due, the favourite. The answer is one JSON
  object `{"dinners": [{"day", "name", "ingredients": [{"name", "amount", "unit"}], "steps": []}]}`.

## Rules

All are checked in code after the model answers (`PlanRules.problems`); a plan that fails is asked for again with the problems
named, up to 4 tries, then `PlanFailed` is thrown (nothing is made up).

1. Exactly 4 dinners, on 4 different days of Monday, Tuesday, Wednesday, Thursday, Saturday and Sunday. Never Friday.
2. Each dinner has a name, at least one ingredient, every ingredient has a name and an amount above 0, and 4 to 6 steps.
3. Nothing spicy: no dinner whose name or an ingredient holds `chilli`, `chili`, `sambal`, `sriracha` or `cayenne`, and no name
   with the word `spicy` or `hot` ("Hotpot" is fine).
4. No dish planned in the previous 3 weeks, no "never" dish, no dish twice in one plan.
5. A favourite that is not within its 3 weeks is due: the plan must hold it. When several are due, the one planned longest ago
   (or never) goes first. So a favourite comes up whenever its 3 weeks have passed, more often than any other dish.
6. When the stock list is not empty, at least one ingredient of the plan is `at home`.

Marking: an ingredient is `at home` when the stock list has an item with the same name (`leek` and `leeks` match) and, when both
amounts are known in the same unit, at least as much as the dinner needs; otherwise `to buy`. Each ingredient is compared with the
stock as it was, so two dinners that both need the last 2 eggs both show them `at home`.

## Swap

`MealPlanner.swap(plan, day)` replaces the dinner on `day` and returns a new plan; the other three dinners are the same
objects. The new dinner has the same rules (not spicy, 4 to 6 steps, not a dish of the last 3 weeks, not "never") and is also not
the old dish or one of the other three. It is marked against the stock list as it is now; `bigShop` stays as the plan had it.
A Friday or a free day is refused (`IllegalArgumentException`).

## Marks from a message or an endpoint

In the one conversation (kitt typed or spoken, Discord), checked after the stock messages and before the home command; no model:

| Message | Effect |
|---|---|
| "make shakshuka a favourite", "mark the lentil curry as favourite", "shakshuka is a favourite", "maak shakshuka een favoriet" | favourite |
| "never plan liver again", "don't plan tripe ever again", "make sprouts never", "plan lever nooit meer" | never |
| "unmark liver" | no mark |

The reply says what was noted. A message with `?` never matches.

`GET /api/meals/marks` on kitt's door (needs `read`) gives `{"count": 1, "items": [{"name": "Liver", "mark": "never"}]}`.
`POST /api/meals/marks` (needs `write`) with `{"name": "Shakshuka", "mark": "favourite" | "never" | "none"}` sets or clears
a mark and returns the list; a missing name or another mark is a 400.

## Tests

The model is stubbed with a careless one: random dishes, sometimes spicy, on a Friday, with 3 or 7 steps, ignoring the history
and the "never" list. So the code's check decides: 5 plans without spicy words, a 3-week history gives no repeats, 5 plans
without the "never" dishes, a favourite in 10 of 10 plans against fewer for every other dish, a stock of 3 items gives 4 dinners
flagged big shop, swap changes one dinner, a failing answer is asked for again.

## The weekly flow (job, approve, swap, shopping list)

**The job** (`PlanJob`) is built like the morning briefing: a timer checks every `announce.tick-seconds`, runs once for the
latest due time (also after downtime, but only on the day it was due), and claims the time before the model is called, so a
failure is not retried in a loop (the conversation then gets "I could not make the dinner plan ..."). It makes the plan for
the **coming Monday to Sunday** (the first Monday after the run day) with `MealPlanner.generate`, stores it as the current plan,
posts it as a card in the conversation and has kitt speak. A week that already has a plan is skipped.

**Setting** (`config/inbox.conf`, `JOB_TIMEZONE` applies): `MEAL_PLAN_DAY` (a weekday name, default `SUNDAY`) and
`MEAL_PLAN_TIME` (`HH:mm`, default `10:00`). An unreadable value falls back to the default.

**Plan now.** The chat door's `plan_now` action (`run_job` needed; `homelab-kitt-door plan_now` from kitt's lookup run) makes
the same plan for the coming Monday to Sunday at once, on its own thread: it answers `202` with `started: true`, or `200` with
`started: false` when that week already has a plan. The card and the speech follow as with the timer; a failure posts the same
"I could not make the dinner plan" card. Kitt's page calls the same on kitt's door: `POST /api/meals/plan/now` (run_job, the
`kitt` client has it). `ChatActions.planNow`, `PlanJob.runMonday`; tests `MealPlanNowTest`.

**Speech.** `Announcer.speakPlanReady` sends an announcement down kitt's stream, like the briefing outside the daily cap and
quiet hours: "The dinner plan for next week is ready: Monday X, Tuesday Y, Wednesday Z and Thursday W." (Dutch when kitt's
language is Dutch). It is spoken only with a kitt tab open, voice on, "Kitt speaks up" on and the quiet control off.

**The current plan** is one JSON value under `meal:plan` in `kv`: the plan, `approved`, the shopping list (after approval) and
a `version` that grows with every change. `GET /api/meals/plan` gives it to kitt's page:

```json
{"status": "none" | "proposed" | "approved", "version": 3, "plan": { ...Plan.toMap()... },
 "shopping": {"count": 8, "ticked_count": 1, "items": [
   {"id": "tomato|g", "name": "tomatoes", "amount": 500.0, "unit": "g", "text": "500 g tomatoes", "ticked": false}]}}
```

`shopping` is null until the plan is approved.

**Card actions** on kitt's door (`write` needed; each returns the same body as `GET /api/meals/plan`):

| Call | Effect |
|---|---|
| `POST /api/meals/plan/approve` | marks the plan approved, records its 4 dishes in the 3-week history, makes the shopping list; 409 when there is no plan or it is approved already |
| `POST /api/meals/plan/swap` `{"day": "Tuesday"}` | replaces that day's dinner with a new one under the same rules, the other three stay; 400 for Friday, a free day or an unknown day; 503 when no new dinner could be made (the plan stays) |
| `POST /api/meals/shopping/tick` `{"item": "<id>", "ticked": true\|false}` | a tick adds the item to the stock list with its amount, an untick takes that amount off again (ticking twice adds once); 409 before approval, 400 for an unknown item |

**Replies** (`PlanChat`, checked first in `ChatActions.plainMessage`, so typed on kitt's page, spoken (the transcript) and
Discord all work; no model): while a plan exists, "yes" (also "yeah", "ok", "ja") approves it **only while it waits for approval**;
"approve the plan", "approve", "looks good", "keur het plan goed" approve it at any time (an approved plan answers "already
approved"); "swap Tuesday", "change Tuesday's dinner", "wissel dinsdag" swap that day's dinner, before or after approval.
Friday and free days are answered without a swap. Messages with a `?` never match, and with no plan nothing is routed.

**Shopping list.** On approval the list holds every "to buy" ingredient of the 4 dinners. An ingredient that dinners share (same
name, same unit) is one line with the amounts added up (500 g tomatoes from 200 g and 300 g); the same name in another unit is a
separate line. It is posted as a notification entry in the conversation (ref `meal:shopping:<monday>:<version>`): kitt shows it as
a checklist card, reading the tick state from `GET /api/meals/plan`, and the Discord bot relays the same entry as a read-only
message (it relays every entry kitt did not show itself), within seconds. The plan card is an entry too (ref
`meal:plan:<monday>:<version>`).

**Swap after approval.** The new dinner is marked against the stock list as it is now; the list is made again from the new plan,
lines that were ticked and are still needed stay ticked, the history is recorded again with the new dish, and a new entry with the
new list is posted, so Discord gets the message again. Items ticked earlier stay in the stock list (they were bought). Not
done in this version: no reminder when the plan is not approved by Monday; it stays unapproved.

## The evening question

**The job** (`EveningJob`, ticked by the same timer as the plan job) asks "Did you make the <dish>?" on each day of the
**approved** plan that has a dinner, once, from the set time on (also after downtime on the same day). It is posted in the
conversation (kitt shows it, the Discord bot relays it; ref `meal:evening:<date>`) and spoken through
`Announcer.speakPlanReady` (only with a kitt tab open, voice on, "Kitt speaks up" on). Nothing is asked on Friday, on the free
days, for a plan that is not approved, or outside the plan's week.

**Setting** (`config/inbox.conf`, `JOB_TIMEZONE` applies): `MEAL_EVENING_TIME` (`HH:mm`, default `20:00`); an unreadable value
falls back to the default.

**Answers** (no model; typed or spoken on kitt's page, or Discord; checked first in `PlanChat`, only while a question is open,
messages with `?` never match):

| Answer | Effect |
|---|---|
| "yes", "yeah", "ja", "yes I did" | every ingredient of that dinner comes off the stock list in the planned amount (`Stock.remove`); state `cooked` |
| "no", "nope", "nee", "no I didn't" | stock list unchanged; state `skipped`; the dish is taken out of the 3-week history of that week, so later plans may use it again |

A skipped dinner is dropped, not moved to another day. A new question replaces an unanswered one.

**On the page.** `GET /api/meals/plan` gives each dinner day in `plan.days` a `state`: `"cooked"`, `"skipped"` or `null`
(not answered yet). State is kept under `meal:evening` in `kv` (outcomes per day for the plan's week, the open question, the
date it was asked). Tests: `EveningJobTest`.
