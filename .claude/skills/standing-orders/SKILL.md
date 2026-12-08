---
name: standing-orders
description: "Turning a typed or spoken rule ('whenever a build fails, retry it once', 'when I get home after dark, lights on') into a stored trigger and action (H-036): what a rule may contain, the read-back and confirm, the voice-approval switch, refusals with a reason, and the recorded English and Dutch test phrases. Use for any task that touches how chat or voice turns a sentence into a rule, its confirm, its storage, or its tests."
---

# Standing orders: a sentence becomes a rule

Written for brief H-036 (`kitt/briefs/H-036-kitt-acts-and-learns.md` in the `product` repo). The brief is the source,
with this repo's docs (`docs/conversation.md`, `docs/voice.md`, `docs/kitt.md`). When this skill and the brief disagree,
the brief wins. Facts neither gives are open points for the build to decide and document: do not invent them. A stored
rule runs under `standing-permissions` (master switch, log, undo, "stop doing that", Chris's usage limit, no API).

## What a rule is

- One trigger and one action. Examples from the brief: "whenever a build fails, retry it once"; "when I get home after
  dark, lights on".
- The action must be one of the learnable actions in `standing-permissions` (home action on the picked list, retry,
  revert PR, restart a service kitt may already restart, re-run a failed job). Nothing else.
- The trigger must be something kitt can observe: H-035's event kinds (`proactive-speech`), a time of day (habit
  proposals such as "hall light at 7:00 on weekdays" need it), or home state and presence once `habit-patterns` adds
  presence. "Home" and "after dark" mean what the first-time setup on the homelab page says (`habit-patterns`):
  the presence entities, and sunset or a set time. Before that setup, a rule that needs them is refused with that
  reason. A trigger kitt cannot observe is refused.

## Refusals (with the reason)

A rule is refused, and kitt says why, when:
- its action is not a learnable action, or names an item not on the picked list;
- its trigger is something kitt can't observe;
- it contains a never-alone item (locks, alarms, heating), whatever Chris says;
- it asks for something that stays Chris's: approving briefs, merging PRs, SSH keys, memory edits, cleaning up a disk.
A refused rule stores nothing.

## Read-back and confirm

- Chris gives a rule in chat or by voice. Kitt reads it back as a trigger and an action, in kitt's character
  (`kitt-persona`), and stores it only after a yes.
- A typed "yes" in chat confirms a rule, like a tap does (Chris, 2026-12-08).
- A spoken yes follows H-033's voice-approval switch (`voice-intents`): while that switch is off, a spoken rule needs a
  tap or a typed yes.
- Anything but a yes stores nothing. Never skip or shorten the read-back: it is the only catch for a misheard rule.
- This narrows, not drops, H-016's "free text never approves" (`chat-clients`): free text only proposes a rule; the
  confirm (tap, typed yes right after the read-back, or spoken yes under the switch) is the approval. A typed yes
  confirms only a rule kitt has just read back, never a brief or a task.
- Reading a rule may use Claude only through Chris's own subscription on the box (the router's `claude` CLI backend,
  `docs/router.md`), never the paid API (Chris: no API usage).
- Interpret strictly. Validate the parsed rule against the lists above; anything that does not parse becomes a
  question back or a refusal, never a stored rule. When unclear, ask (as `home-chat-intent` does).

## Test phrases (recorded, English and Dutch)

- A recorded set of English and Dutch test phrases, kept in the repo and run by the tests, leads to the right stored
  rule or the right refusal.
- Cover: the brief's two examples; each learnable action; each never-alone item (refused); something that stays
  Chris's (refused); a trigger kitt can't observe (refused); an unclear sentence (asks); a confirm by tap; a typed yes; a spoken
  yes with the voice-approval switch on and off; a no; no answer.
- `voice-intents` (H-033) says English only and that a later brief adds Dutch: H-036 is a brief that asks for Dutch
  phrases for standing orders. That does not add Dutch to H-033's other test phrases.

## Open points for the build to decide and document

Which model reads a sentence as a rule (local model, or Claude on the subscription; the brief does not say), how long
the read-back waits, and the rule's stored format.
