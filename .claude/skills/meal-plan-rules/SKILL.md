---
name: meal-plan-rules
description: "Rules for kitt's weekly dinner plan (H-039): 4 dinners plus a fixed Friday takeaway, portions for one, nothing spicy, no same dish within 3 weeks, favourites come up more, 'never' dishes excluded, a nearly empty cupboard planned anyway and flagged 'big shop this week', and what each dinner contains. Use when building or changing the plan generator, its prompt, the plan card, swap, approval or the shopping list made from a plan."
---

# Meal plan rules

Written for brief H-039 (`kitt/briefs/H-039-weekly-dinner-planner.md` in the `product` repo). The brief is the source.
What it does not give (unit, table, route and card names, the prompt's wording, the exact times) is for the build to
decide and document, not for this skill to invent. Open in the brief: whether an unapproved plan is reminded about on
Monday, and whether a skipped dinner moves or is dropped (proposal: dropped, the dish stays available).

## The week
- The plan covers the coming Monday to Sunday and is made on Sunday (proposal: 10:00, settable).
- Exactly 4 cooked dinners. Friday is always shown as "takeaway" and is never planned. The other two days are free.
- Portions are for one person (Chris alone).

## Each dinner
- A name.
- Ingredients with amounts for one, each marked "at home" or "to buy", matched against the stock list at planning time.
- A method of 4 to 6 steps, short enough for kitt to read out.
- At least one main ingredient from the stock list when the stock holds a dish's main ingredients.

## Rules the generator must keep
- Nothing spicy. No chilli, sambal, sriracha or cayenne in a name or ingredient list, and no dish name with "spicy" or "hot".
- No dish that was planned in any of the previous 3 weeks. An approved plan's 4 dishes count as planned from approval.
- Dishes are proposed freely by Claude. A dish Chris marked as favourite can be planned again once its 3 weeks have
  passed and comes up more often than other dishes. A dish marked "never" is kept out of every plan.
- A stock list of 3 items or fewer still gives 4 dinners. The card says "big shop this week" with the number of items
  to buy.

## Swap and approve
- Approve is one action on the whole plan, by button on the card or by "yes" / "approve the plan" typed or spoken.
- Swap replaces only the named dinner (button, or "swap Tuesday") with a new one under the same rules; the other three stay.
- A swap after approval updates the shopping list card and sends the Discord message again with the new list.

## Shopping list from a plan
- Approval creates a list of every "to buy" ingredient of the 4 dinners. An ingredient two dinners share appears once, amounts added.
- The list is a checklist card on kitt's page and a Discord message within a minute. In Discord the list is read-only.

## Tests (fake model, fake clock, fake stock and history)
- 5 generated plans: no spicy word. Plan with a 3-week history: no name from it. 5 plans after "never": the dish is absent.
- 10 plans: a favourite is proposed more often than a non-favourite once its 3 weeks have passed.
- Stock of 3 or fewer: 4 dinners and the "big shop this week" flag. Never a dinner on a Friday.
- Swap changes exactly one dinner. Shared ingredients are summed once.
