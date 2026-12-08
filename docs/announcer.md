# The announcer: kitt speaks first (H-035)

Turns box events (`docs/events.md`) into announcements and delivers them to kitt or Discord. Code:
`backend/src/main/java/dev/homelab/inbox/announce/` (`Announcer`, `AnnounceTexts`, `AnnounceSettings`, `AnnounceStore`,
`Presence`, `Briefings`), the routes in `door/KittDoor.java` and the stream in `door/KittStreams.java`. Test: `AnnouncerTest`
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
   (`shown_in_kitt` in `discord-bot/bot_core.py`) and posts the others, one message per group.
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
| `POST /api/announcements/settings` | write | any of `quiet` (`1h`, `tomorrow`, `off`), `quiet_start` + `quiet_end` (`HH:mm`), `language`, `heard`; answers the settings |
| `POST /api/offers` | read (+ `approve` for open it, `start_task` for the rest) | `{announcement, offer, confirm: "tap"\|"voice", answer}` |

Greeting: due when kitt was away at least 30 minutes or this is the first greeting of the local day, once per visit (a visit
starts when the first stream opens; the previous visit's end is stored as `last_seen`). It lists what changed since then
grouped by kind, leaves out what was announced while kitt was open and what an earlier greeting carried, and is one line
("Welcome back. All quiet.") when nothing changed. It is not counted in the cap and not held back by quiet hours. The greeting
also carries the morning briefing when `Announcer.briefings(Briefings)` has one unplayed (the hook the briefing task fills);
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
