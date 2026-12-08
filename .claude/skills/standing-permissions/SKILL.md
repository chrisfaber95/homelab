---
name: standing-permissions
description: "The rules for kitt acting on its own (H-036): which actions can get a standing permission, the never-alone list (locks, alarm, heating), asking after 3 yeses within 30 days, telling Chris afterwards with undo and 'stop doing that', the one action log, the 'Kitt acts on its own' master switch, kitt's daily task limit, and the tests that prove nothing runs without a permission. Use for any task that touches the act-by-itself loop, the store of learned permissions, the action log, undo, the master switch or their tests."
---

# Standing permissions: when kitt may act without asking

Written for brief H-036 (`kitt/briefs/H-036-kitt-acts-and-learns.md` in the `product` repo). The brief is the source,
with this repo's docs: `docs/kitt.md`, `docs/home.md`, `docs/conversation.md`, `docs/jobs.md`, `docs/admin.md`,
`docs/voice.md`. When this skill and the brief disagree, the brief wins. Facts neither gives are open points for the
build to decide and document (listed at the end): do not invent them.

It builds on: `proactive-speech` and `kitt-persona` (H-035: events, offers, announcements, briefing, character),
`home-actions` (H-019: the picked list, the allowed actions, per-client switch) and `voice-intents` (H-033: the
voice-approval switch). H-035 is not built yet when this brief was written: build H-036 after it. Rules from those
skills still hold unless this one says otherwise. Standing orders are in `standing-orders`, habit proposals in
`habit-patterns`; both produce rules that this skill's loop runs.

## What already exists and what is missing

Feasibility note (2026-12-08, in the brief's Open questions; check the code before relying on it): every action has a
method the box can call, but nothing calls one on the box's own initiative.

- Exist: `HomeService.act` (home actions on the picked list), `TaskActions.retry` (retry a failed task or build),
  `TaskStore.newTask` (start an inbox task, e.g. the revert PR), `JobEngine.dispatch` (run a job), and the restart
  action of `homelab-admin` through `frontdoor/AdminSocket` (`docs/admin.md`).
- Missing: the act-by-itself loop; a writable store for learned permissions and rules (next to `HomeStore` or in the
  inbox database, `docs/inbox-db.md`); one action log with undo.
- Call the existing methods. Do not add a second path to Home Assistant, the task queue, jobs or `homelab-admin`.

## What can get a standing permission (nothing else)

| Action | Calls | Undo |
|---|---|---|
| home action on an item on H-019's picked list (light, switch, scene, automation) | `HomeService.act` | restore the item's previous state |
| H-035's "retry" for a failed inbox task or build | `TaskActions.retry` | stop the retried task while it is still running; once finished, no undo |
| H-035's "prepare a revert PR" for a failed deploy | `TaskStore.newTask` | close the revert PR |
| restart a crashed service the box already lets kitt restart | `homelab-admin` restart via `AdminSocket` | none: the announcement says so |
| re-run a failed scheduled job | `JobEngine.dispatch` | stop it while running (if the job engine can); a finished re-run has no undo, and the announcement says so |

- "Already lets kitt restart": only units kitt may restart today. If no such permission exists for the kitt client,
  this action is not available; do not widen kitt's rights for it (`config/clients.json`, `docs/admin.md`).
- The home-action rules of `home-actions` still apply on every act: picked list, allowed actions, kitt's home switch.
  The box checks them on every call, also when the caller is the loop.

## The never-alone list

- Locks, alarms (alarm panels) and heating (climate) can never get a standing permission, whatever Chris says.
- Kitt never asks for one, refuses a standing order containing one (`standing-orders`), and never proposes one as a
  habit (`habit-patterns`). One test tries all three ways.
- These kinds are not on the picked list today (`HomeService.KINDS` is light, switch, scene, automation, sensor), but
  do not rely on that alone: check the never-alone list by Home Assistant domain where permissions and rules are
  stored and again where the loop acts, so a later change to the picked kinds cannot open it.
- Also never by itself (out of scope, stays Chris's): approving or denying briefs, merging PRs, SSH keys, memory
  edits, cleaning up a full disk.

## Nothing runs without a match

- Without a matching standing permission or confirmed rule, kitt acts only after a tap or a spoken yes, as in H-035
  (`proactive-speech`, offers). A spoken yes follows H-033's voice-approval switch (`voice-intents`).
- A test with a fake event feed (H-035's) shows nothing runs on its own when no permission or rule matches, when the
  master switch is off, and when the daily task limit is reached.

## Learning from yeses

- When Chris has confirmed the same kind of offer for the same kind of thing 3 times within 30 days, kitt asks once:
  "Shall I do this myself from now on?" (in kitt's character, `kitt-persona`).
- Yes stores the standing permission. No: kitt does not ask about that action again for 30 days.
- Never ask for a never-alone item.
- A test with the fake event feed: the question appears after the 3rd yes, not after the 2nd; and not again within
  30 days after a no.

## Acting and telling afterwards

- When kitt acts on its own, it announces it afterwards as an H-035 announcement, in kitt's character, saying which
  permission or rule it used.
- Each announcement offers "undo" where the table above has one, and says there is no undo where it has none.
- Each announcement offers "stop doing that". Tapping it or saying it removes that permission or rule at once (the
  next matching event asks again, as without a permission).
- Announcements reach kitt over its existing chat stream (push, `live-updates`), or Discord when no kitt tab is open,
  as in `proactive-speech`.

## The one action log

- Every action kitt takes on its own goes into one log: time, action, the permission or rule it used, and whether it
  was undone. Undo updates the entry; it does not add a separate untracked path.
- Store what undo needs (the item's previous state, the task id, the PR) with the entry, before acting.
- Chris can read the log in kitt. Serve it from the box; kitt keeps no copy (`jarvis-adapter` in the kitt repo).
- Home actions also stay in the H-019 home log (`HomeStore.log`), as for any home action.

## Daily task limit

- Tasks kitt starts on its own (retry, revert PR) count against kitt's existing daily task limit (`tasks_per_day` of
  the kitt client in `config/clients.json`, default `CLIENT_TASKS_PER_DAY`).
- When the limit is reached, kitt goes back to asking and says why. No separate cap for acting alone (Chris's choice).

## Master switch "Kitt acts on its own"

- One switch on the homelab page (kitt section), off by default, effective without a restart. Build it the way the
  existing switches are built (`docs/voice.md`, "On the homelab page"; settings read on every use).
- Off: kitt acts on nothing by itself, but keeps the learned permissions and rules. Back on: they apply again.
- A test: switch off, matching event, nothing runs; switch on, same event, it runs; the permissions are unchanged.

## On the box

- The deployed-box checks of H-034 and H-035 still pass.
- After every deploy, a check sends a fake failed-build event with a test permission and sees one action, one
  announcement and one log entry.

## Tests that must exist

Fake event feed with an injectable clock: no permission means no action; each learnable action with a permission acts
once; the never-alone list in all three ways; 3rd yes asks, 2nd does not; a no silences for 30 days; undo per action
kind (and "no undo" for restart and finished re-run); "stop doing that" by tap and by voice; master switch off and on;
daily limit reached; one log entry per action.

## Open points for the build to decide and document

- What "the same kind of offer for the same kind of thing" is: the key a permission is stored under (for example
  action plus item, repo or job). The brief gives no granularity.
- Where the store lives (next to `HomeStore` or in the inbox database) and the log's format.
- What happens when "Kitt speaks up" (H-035's switch) is off while "Kitt acts on its own" is on: the brief requires
  telling afterwards but does not say. Ask Chris; do not decide silently.
- Whether act-alone announcements follow H-035's spoken cap and quiet hours (the brief does not say; by
  `proactive-speech` they would be ordinary announcements).
- How the deployed check's test permission and fake event are kept from touching a real task, a real home item, Discord
  or the daily cap.

Still open in the brief (Chris to confirm): the master switch off by default; "no cap" meaning no separate cap but the
existing daily task limit.

## Only Chris can check

After two weeks, kitt acts by itself a few times a day and Chris undid or took back fewer than one in ten. Never mark it
met.
