# Dinner plan (H-039)

The weekly dinner plan for kitt: four dinners for one person, built from the stock list, the dish history and Chris's
dish marks. This part is the generator, its rules and the marks. The Sunday job, approve, the swap buttons, the
shopping list and the evening question are other tasks of H-039 and build on the functions below.

Code: `backend/src/main/java/dev/homelab/inbox/meal/` (`MealPlanner`, `PlanRules`, `Plan`, `DishMarks`, `PlanHistory`,
`MealMarksChat`, `MealModel`, `MealConfig`). Tests: `MealPlannerTest`, `MealMarksChatTest`, `door/MealMarksDoorTest`.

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
