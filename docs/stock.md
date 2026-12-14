# Stock list (H-039)

What is at home, kept by the backend for kitt and Discord. It is the base for the weekly dinner plan (H-039); this part
only holds the list and the ways to change it. The plan, the shopping list and the evening question are other tasks.

Code: `backend/src/main/java/dev/homelab/inbox/stock/` (`StockItem`, `Stock`, `StockParser`, `StockChat`, `StockConfig`).
Tests: `StockTest`, `door/StockDoorTest`.

## Storage

One JSON array under the key `stock:items` in the `kv` table (the same place the announcer and the conversation use for
small state). Each item is `{"name", "amount", "unit"}`; `amount` and `unit` are null when no amount was given.
Names are lower case; "leek" and "leeks" are the same item (a naive singular), and the last spelling used is shown.
Weights and volumes are kept in `g` and `ml` (`1.5 kg` is `1500 g`, `1 l` is `1000 ml`) so they can be added and
subtracted. Other units are kept as said: `tsp`, `tbsp`, `cup`, and containers (`bag`, `pack`, `can`, `jar`, `bottle`,
`box`, `bunch`, `loaf`).

## Message forms

Every message of the one conversation passes `ChatActions.plainMessage` first: typed on kitt's page, spoken on kitt's page
(the transcript), and Discord. A stock message is carried out, and the reply (written to the conversation as the box's
answer) says what changed and shows the whole list ("At home now: eggs, rice, 2 leeks."). No model is used; the forms are
fixed, English and Dutch. A message that matches none goes on to the home command and the answer path. Messages with a
`?` never match.

| Form | Examples | Effect |
|---|---|---|
| add or update | "I have eggs, rice and two leeks", "I bought 500 g rice", "there is milk in the fridge", "ik heb eieren en rijst" | each item is added; an amount replaces the old amount, no amount keeps it |
| gone | "the rice is gone", "I'm out of eggs", "no more rice", "I have no rice left", "de rijst is op", "ik heb geen rijst meer", "remove rice from the stock" | the item is removed; an item that was not there is named in the reply |
| less | "less rice", "I'm low on rice", "the rice is running low", "bijna geen rijst" | the item stays, its amount is forgotten (not guessed) |
| used | "I used 2 eggs" | the amount is taken off; more than is there drops the item |

"Gone" versus "less": gone wording (gone, finished, used up, out of, no more, no ... left, op, weg, geen ... meer) removes;
comparative or low wording (less, low on, running low, bijna) keeps the item without an amount. "I have 200 g rice left"
is an update with an amount, not a removal.

Amounts are loose. A number or number word (`2`, `two`, `a`, `half`), optionally with a unit ("500 g", "a bag of"), is
stored. "some", "a few", "a bit of", "wat", "een paar" and anything else unclear give an item without an amount.
An "I have ..." list is only taken when every part is at most three words and has none of a short list of non-food
words ("to", "that", "question", "cold", ...). That keeps "I have to go" from being a stock message; an odd phrase like
"I have a plan" can still slip through only if it is on neither list, so extend `NOT_FOOD` when one does.

## Functions for later features

`Stock` (a bean; in Java call `stock.add(...)`) takes one item (`List.of(item)`) or a list:

- `add(items)`: adds to the stock. Same unit: the amounts add up. Unknown amount on either side: the known amount stays.
  A different unit: the new amount replaces the old one.
- `remove(items)`: takes from the stock and never fails. No amount given, an unknown amount in stock, or more than is
  there: the item is dropped. A different unit than the stock's leaves the item alone. An item not in stock is ignored.
- `set(items)`: what chat uses for "I have ...": the amount replaces the old one.

`StockItem.of(name)` and `StockItem.of(name, amount, unit)` build items; use grams and millilitres for weights and volumes.

## Endpoint

`GET /api/stock` on kitt's door (needs `read`):

```json
{"count": 2, "items": [
  {"name": "rice", "amount": 500.0, "unit": "g", "text": "500 g rice"},
  {"name": "leeks", "amount": 2.0, "unit": null, "text": "2 leeks"}]}
```

`amount` is null for items without one.
