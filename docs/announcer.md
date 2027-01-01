# The announcer: kitt speaks first (H-035)

Turns box events (`docs/events.md`) into announcements and delivers them to kitt or Discord. Code:
`backend/src/main/java/dev/homelab/inbox/announce/` (`Announcer`, `AnnounceTexts`, `AnnounceSettings`, `AnnounceStore`,
`Presence`, `Briefings`, `MorningBriefing`, `Persona`), the routes in `door/KittDoor.java` and the stream in `door/KittStreams.java`. Tests: `AnnouncerTest`, `AnnouncerRoutesTest`
(drives every part with the fake event feed). The rules are in the skills `proactive-speech` and `kitt-persona`.

## Flow

1. A `ChangeBus.Kind.EVENT` arrives. Events join a group; the group closes **2 minutes after its first event**
   (`announce.window-seconds`, checked every `announce.tick-seconds`, 5 s). A red health check closes the group at once.
   Test events (fake feed) are grouped apart from real ones.
2. At close, every event is **claimed** (`kv` key `announced:<event id>`, insert once), so no event is announced twice: not
   after a restart (`recover()` re-reads the last 15 minutes), not after a reload, not with several tabs. An event the
   greeting already carried is dropped.
3. "Kitt speaks up" off: events are claimed `off`, nothing goes anywhere.
4. One announcement per group (`kv` `announcement:<id>`): `text`, `remark` (the dry remark, only for good news, kept apart
   so tests can check failures have none), `kinds` (counts), `events`, `offers`, `needs_now`, `spoken`, `target`, `link`.
5. **Kitt open** (an announcement stream is open): a conversation entry with ref `announce:<id>:kitt`, and the announcement
   on the stream. **No tab open**: the entry has ref `announce:<id>:discord` and a `link` that opens it in kitt
   (`KITT_PUBLIC_URL`, default the HTTPS gate). The Discord bot skips entries from client `announcer` whose ref ends `:kitt`
   (`shown_in_kitt` in `discord-bot/bot_relay.py`) and posts the others, one message per group.
6. Test events appear on the stream only: no conversation entry, never spoken, counted or sent to Discord.

Texts are templates in English and Dutch (formal "u"), in the persona's voice; failures are plain. No Claude call, no model.
Language: the setting `language` (auto, en, nl: kitt's picker); for auto the `?language=` hint of the greeting call, else
the `heard` language the app last reported, else English.

## Spoken or on screen

`spoken` is true only when a tab is open, voice is on (`voice:enabled`) and then: a red health check always (the only
"needs Chris now" kind, not counted); anything else only outside quiet hours and the quiet control, and while fewer than
**8** were spoken that local day (counted atomically). Otherwise it is on screen only. With several tabs open only the
newest stream gets `spoken: true`, so a line is never spoken twice.

Quiet hours: default 23:00 to 07:00 local time (`JOB_TIMEZONE`), editable. The quiet control: `1h`, `tomorrow` (until local
midnight) or `off`.

## The stream

`GET /api/announcements/stream` on kitt's door (same checks as the other streams; needs `read`). First `retry: 3000`, then
`event: snapshot` `{announcements: [newest 20, each with spoken:false, replayed:true], settings}`, then `event: update` with
one announcement (its `id` is the SSE id), and a `: keep-alive` every 10 s. An open stream is kitt's presence; a closed tab
is noticed at the next heartbeat (up to 10 s) and until then still counts as open.

## Routes (kitt's door)

| Route | Needs | Does |
|---|---|---|
| `GET /api/announcements` | read | the snapshot above |
| `GET /api/greeting[?language=en\|nl]` | read | `{greet: false}` within the same visit or when kitt speaks up is off; else `{greet: true, text, spoken, changed, kinds, briefing, language}` |
| `POST /api/announcements/settings` | write | any of `quiet` (`1h`, `tomorrow`, `off`), `quiet_start` + `quiet_end` (`HH:mm`), `briefing_time` (`HH:mm`), `language`, `heard`; answers the settings |
| `POST /api/offers` | read (+ `approve` for open it, `start_task` for the rest) | `{announcement, offer, confirm: "tap"\|"voice", answer}` |

Greeting: due when kitt was away at least 30 minutes or this is the first greeting of the local day, once per visit (a visit
starts when the first stream opens; the previous visit's end is stored as `last_seen`). It lists what changed since then
grouped by kind, leaves out what was announced while kitt was open and what an earlier greeting carried, and is one line
("Welcome back. All quiet.") when nothing changed. It is not counted in the cap and not held back by quiet hours. The greeting
also carries the morning briefing when `Announcer.briefings(Briefings)` has one unplayed (the hook `MorningBriefing` fills, see below);
it calls `played` so it is not repeated. The greeting is written to the conversation as `greeting:<day>:kitt`.

Offers: failed task or build gets **retry** (the page's retry), a failed deploy **prepare a revert PR** (starts an inbox task
as kitt, `start_task` and the daily cap apply), a waiting brief **open it** (names the brief; the existing approval and its
confirm do the approving). An offer runs only with `confirm: tap`, or `voice` when "Approve by voice" is on and `answer`
is a spoken yes (H-033's switch; the read-back and the 30 s are the app's). Without a confirm: 400, nothing runs. An offer can
be taken once (409), and only offers of a stored announcement exist (404 otherwise).

## Settings and switch

`kv` keys `announce:*` (`quiet_start`, `quiet_end`, `quiet_until`, `language`, `heard`, `spoken:<day>`, visit times), read on
every use, no restart. The switch **Kitt speaks up** is `switch:kitt_speaks`, on by default, in the Kitt section of the homelab
page (`POST /discord/kitt_speaks/on|off`); it is also off while kitt itself is off.

## Fake events and the deploy check

A test event whose payload has `"flush": true` is delivered at once, without waiting for the 2-minute window and without flushing
the real events that are waiting (`Announcer.flushTests`). The check after every deploy uses it (`docs/voice.md`, "Deployed check").
Spoken announcements are made with `POST /api/voice/speak` (`docs/voice.md`, "Speech outside a voice turn").

## Results of work kitt started (H-041)

`results/ResultFollowups` posts what became of work kitt started, without Chris asking, into the conversation it came from
(`CiResults` does the CI part). The link comes from `work_links` (`WorkGate`: task id or PR to conversation id).

| Result | Trigger | Line |
|---|---|---|
| PR opened | a task kitt started gets `pr_url` and `pr_number` (change bus `TASK`); event `pr_opened` | "Pull request opened in <repo>#<n>: <title>." and the link |
| Task done or failed | the existing `task_done` / `task_failed` event of a linked task | "Task #<id>: ..." with the task's `summary` or `note` |
| CI green or red | a poll every 30 s of each linked PR that is still open (the PR of a linked task, or one kitt's session opened); events `ci_green`, `ci_red`, once per head commit | "CI is green on <repo>#<n>." |

- **Any repo of `config/repos.conf`**, not only brief tasks. A repo outside it is ignored. A linked PR is watched for 3 days.
  A PR that is no longer open is marked done (`results:ci-closed:<repo>#<n>`) and not read again. CI is read as the poller does
  (`check-runs`, else the Actions runs of the commit, plus the commit status); pending or no CI posts nothing.
- **Polled, not pushed:** GitHub reaches the box only through the one webhook path, which nothing here relies on.
- **Once:** each result is claimed first (`kv` key `results:result:<event id>`, inserted once), so it is posted once with several
  tabs open and after a restart (`recover()` reads the last 15 minutes; the CI event id carries the head sha).
- **Where:** a conversation entry (client `results`, kind `notification`, ref `result:<conversation id>:<event id>`, the PR link in `link`).
  It goes down the existing chat stream, so no tab polls. Discord gets it like any entry: the bot skips only the announcer's `:kitt`
  entries, its own echoes and progress lines (`ref: progress`), so Discord has results and never progress.
- **Spoken:** the events also go through the announcer above, so grouping (2 minutes), the daily cap, quiet hours, the quiet control,
  "Kitt speaks up" and "kitt open" apply unchanged. A red CI or a failed task is not "needs Chris now". The announcer writes no
  second conversation entry for an event that was posted here (`Announcer.results`); other events in the same group still do.
- Test events (the fake feed) are never posted. Test: `ResultFollowupsTest` (fake GitHub, fake feed, pixel-quest PR).

## The morning briefing

Code: `announce/MorningBriefing.java`; test: `MorningBriefingTest`. A daily job of the box's own: it uses the job mechanism's
cron and time zone (`read/Cron`, `JOB_TIMEZONE`, a time that was due runs once, also after downtime, but only on the day it
was due) but is not a file in the data repo, because its time is a kitt setting.

**Settings** (`kv` `announce:*`, read on every use, no restart; set with `POST /api/announcements/settings`):

| Setting | Default | Meaning |
|---|---|---|
| `briefing_time` | `07:30` | local time (`JOB_TIMEZONE`) the briefing is prepared, `HH:mm` |
| `language` | `auto` | the language picker: the briefing and chat answers follow it (`auto` follows the last language kitt heard, else English) |
| switch **Kitt speaks up** | on | off: no briefing is made, so no Claude call and nothing is sent |

**What it says**, in this order: what happened overnight (box events of the last 12 hours, test events left out), what waits
for Chris (draft briefs), health (the monitor state from the event watcher) and forge's progress (forge's own `/api/state` via
`read/Forge.status()`; forge has no events, `docs/events.md`).

**Claude: at most one call a day.** The day is claimed (`kv` `announce:once:briefing:<day>`) before the call, so a restart, a
second tick or a changed time cannot make a second one; the test `MorningBriefingTest` counts the calls. The call is without
tools (the router's `RouteClaude`), with `Persona.rules` and the facts in the prompt. When Claude fails, answers nothing or the
text is over the bound, kitt's template says it instead (no retry). The greeting and announcements use no Claude call.

**Length.** At most `MorningBriefing.MAX_WORDS` = 110 words (the text is cut after its last full sentence). At the slow
2.5 words a second that is 44 seconds, under the 60 seconds of the brief; the tests check the word count and the estimate for
Claude's text, the template and a bad night in Dutch. The speech service has not measured it: only the estimate.

**Delivery** (`Announcer.deliverBriefing`): with a kitt tab open a conversation entry `briefing:<day>:kitt` and an
announcement on the stream (spoken when voice is on; the briefing is outside the cap and the quiet hours, since Chris chose its
time). With no tab open the entry is `briefing:<day>:discord`, which the Discord bot posts (the same `:kitt` filter), and the
text is kept for the greeting: the first time kitt is opened that day the greeting appends it and marks it played, so it is not
repeated. A briefing that went to kitt is never played by the greeting.

## The character

`announce/Persona.java` holds the character of the `kitt-persona` skill once (polite British butler, dry humour, short
sentences, no jokes on failures, formal "u" in Dutch) and the language line. Every model call that writes kitt's words starts
with it: the briefing and the chat answers (`voice/ClaudeVoiceAnswerer`, typed or spoken requests that go to Claude), in the
language of the picker (`AnnounceSettings.effectiveLanguage`). The templates of `AnnounceTexts` and the briefing's fallback
follow the same rules by hand. Whether it sounds right in English and Dutch is for Chris to judge. Not covered: answers the
private search service writes itself (`search/answer.py`) and the home command replies, which keep their own wording.
