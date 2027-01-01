# The conversation (H-016)

The box keeps one conversation with Chris, in the Java backend's PostgreSQL database (table `conversation`, since H-024 M4; before
that in `inbox.db`), so it survives a restart. The Java backend is the only writer; the chat door (`backend/.../door/ChatDoor.java`) checks the client token. Details, rollback and checks: `docs/inbox-backend.md`, "Conversation store (M4)". Clients (the Discord bot, later
Jarvis) keep no history of their own.

## What is stored

Every entry has `id` (the cursor), `time` (UTC), `author` (`chris`, `claude`, `box` for notifications, `system`),
`client` (the way it came: `page`, `discord`, `ntfy`, `inbox`, ...), `kind`, `text`, an optional `link` and a `ref`
(`task:12`, `brief:H-016`).

| kind | written by |
|---|---|
| `message` | Chris: a task or reply from the page (or a client with `write`) |
| `question` | Claude's question on a task (full text, with a link to the task) |
| `answer` | Claude's answer to a task |
| `notification` | every `notify()` call (the ntfy push), with the full text and link; ntfy itself gets the text cut to 300 characters. Questions and answers are stored as `question` / `answer` instead (also those of brief and routing tasks) |
| `approval` | Chris approving a brief, on the page or from a client (after the confirm step) |
| `approval_request` | step one of an approval from a client: waiting for confirmation (without the token) |

Text and link are scrubbed with the memory's secret filter (`config.SECRET_RE`) before they are stored: the match is
replaced by `[removed: looks like a secret]`, the rest stays. Entries are cut at 20000 characters. Storing never breaks
the caller: if it fails, the notification is still sent and the failure is in the journal.

## Continued conversations (H-037)

The one shared conversation is cut into *conversations*, each with a start. Kitt and Discord continue the current one:
neither keeps history of its own, and a follow-up in either sees what was said in both. Code:
`backend/.../conversation/ConversationSessions.java`; state: one JSON value in `kv` (`conversation:sessions`, written
only by that class). An ended conversation is not deleted: it is the range of entries it covered, so it stays readable.

- **What Claude sees.** *Quick answer* (`ClaudeVoiceAnswerer`): every said entry of the current conversation (kinds
  `message`, `question`, `answer`; notifications are left out), oldest first, with who and from which client, nothing cut
  to a window, then the question and the box notes. *Lookup run* (`bin/homelab-kitt-assist`, `docs/kitt.md`): one Claude
  session per conversation. The first lookup starts it (`--session-id <uuid>`) and is told the conversation so far; every
  later lookup resumes it (`--resume <uuid>`) and is told only what was said since the last one. If Claude no longer has
  the session ("No conversation found") it is replaced once, started again from the whole conversation.
- **Discord.** A plain message that is not a home command goes to the chat action `ask` (permission `ask`): Claude answers
  exactly as in kitt, with every earlier message of both clients, and the answer is stored as the box's answer (client
  `discord`, ref `ask`; the bot does not relay it back, it already showed it). So a follow-up in either client sees both.
  When "Kitt uses Claude" is off or Claude gives no answer (`answered: false`), the bot asks the private search as before;
  that answer is shown in Discord only, not stored.
- **Idle rule.** A message from Chris that comes `CONVERSATION_IDLE_MINUTES` or more after the last said entry (his or
  the box's answer) starts a fresh conversation: 44 minutes continues, 45 starts fresh. The default is 45. The value is
  read on every message from `kv` `conversation:idle_minutes` (`ConversationSessions.setIdleMinutes`; the homelab page's
  "Kitt conversations" section edits it: `POST /kitt/idle`, field `minutes`), else `CONVERSATION_IDLE_MINUTES` in `config/inbox.conf`, else 45. A box answer arriving late
  never starts a conversation. A conversation begins with its first message, so the start time is that of the first message.
- **New conversation.** `POST /api/conversations/new` on kitt's door (permission `write`) and the Discord command
  `!new` / `/new` (action `new_conversation`) end the current conversation and start a fresh one: the next message has no
  earlier context and the first lookup starts a new Claude session. A conversation with no messages is dropped silently.
- **Reading them (kitt's door, loopback like the rest, permission `read`).** `GET /api/conversations` gives
  `{current: {id, started, last, messages}, past: [{id, started, ended, reason: idle|manual, messages}], idle_minutes}`;
  `GET /api/conversations/<id>` the conversation with its `entries` (everything said, approvals included);
  `GET /api/clients/kitt` also carries `conversation` (the current one), so kitt can show when it began.
- **When one ends** (idle or manual) `ConversationSessions` calls every `ConversationSessions.Listener` bean once with the
  `Ended` record: id, start, end, reason and its full messages. Nothing summarises it here; a listener does that
  (`ConversationSummaries`, next section). A listener that fails is logged and does not stop the fresh conversation.
- **Effect on Claude usage.** See the PR of this change; in short, the quick answer prompt grows with the conversation
  (Haiku, short messages), a resumed lookup session grows in context but each lookup after the first is told only the
  new messages, and the idle rule is what bounds both: after 45 quiet minutes the next message starts from nothing.

## Summaries of ended conversations (H-037)

A conversation that holds an idea run's result (H-038, `docs/kitt.md`) gets an `ideas` part in its summary.

`ConversationSummaries` is the listener that summarises every ended conversation, however short (one message is enough;
only a conversation with no messages has nothing to summarise).

- **One summary, by Claude, once.** The end hook makes a record at once (so nothing is skipped), then one Claude run
  (`RouteClaude.route`, no tools, share id from 800000) turns the scrubbed transcript into JSON with `decisions`, `facts`,
  `commands` and `small_talk`. The box renders the note itself, so the order is fixed: **Decisions**, **Facts**,
  **Commands** (what Chris asked kitt to do, home commands included, and whether it worked), **Small talk**. An empty part is
  left out. Small talk is headed as such and says it is kept to train kitt's tone and as a note for Chris. The prompt asks for
  plain sentences with no internal ids, and UUIDs are stripped from the note anyway. If Claude fails the record stays
  `pending` (shown so on the page) and is tried again at the next end of a conversation; a conversation is never counted
  as done without a summary.
- **No secrets.** The transcript is scrubbed with `ConversationStore.scrub` (`SECRET`) before it goes to Claude, and the
  rendered note again before it is stored or written.
- **The second brain's inbox.** The note is one new file, `<date>-kitt-conversation-<HHmm>.md` (the conversation's date
  and start), written with `CREATE_NEW` into `SECOND_BRAIN_INBOX` (default `/srv/obsidian/second-brain/raw/inbox`, the path
  the global `/ingest` skill writes to; the name fits `second-brain-ingest`'s rule). Nothing else in the vault is read or
  written, and no wiki page is touched. The user unit `second-brain-inbox.path` (claude) sees the new file and runs `second-brain-ingest --all`, the same vault session as an `/ingest` note, which moves it to `raw/sources/` (`tests/test_summary_ingest.py`); the homelab page then shows it as processed. A failed run is retried by the daily `second-brain-inbox.timer`.
- **Fallback.** Every summary is also kept in the box's own store, `kv` `conversation:summaries` (JSON). When the write fails
  (no access, the path missing or read-only) the failure is logged (`the note could not be written to the second brain's
  inbox`), the record says `kept`, and the fresh conversation has already begun. A `kept` summary is written again at
  every start of the backend and after every ended conversation, without asking Claude again, until the write works.
  Access: `inbox-runner` is in group `obsidian` (`scripts/21-inbox.sh`); see "Can it write?" in `docs/kitt.md`.
- **Answers.** `ClaudeVoiceAnswerer` adds summaries to the quick answer's prompt and the lookup run's only when they are
  relevant (`ConversationSummaries.promptBlock(question)`), with the instruction to say the answer comes from an earlier
  conversation. A question that neither points back at an earlier conversation ("last time", "what did we decide",
  "vorige keer", ...) nor shares at least two distinctive words with a saved summary gets none. One that points back gets
  the summaries sharing a word with it (best first, at most 10), or the newest 3 when none does, so the answer can say
  it has nothing. One on the subject of a summary, without "last time", gets that summary. Small talk is included.
  The idea run's prompt never has summaries. Discord's answer goes through the same answerer.
- **The habit pass (H-036).** `ConversationSummaries.forHabitPass(anonymise)` returns the summaries, small talk included,
  only after each has gone through the `anonymise` step the pass gives it, the same step it applies to its other input. The
  weekly pass itself is not on `main` yet; it calls this when it is built.
- **The homelab page.** `GET /api/overview` has `kitt_memory: {idle_minutes, summaries: [{date, first_line, vault}]}`; `vault`
  is `waiting` (the note is in `raw/inbox`), `processed` (the vault moved it out), `kept` or `pending`.

## Clients and permissions

`config/clients.json` lists each client with its permissions: `read`, `write`, `ask`, `start_task`, `answer`,
`approve`, `run_job`, `research`. It is read on every request, so a change needs no restart (installed by `scripts/21-inbox.sh`).
An action without the permission is refused, and the refusal goes to the journal and to the table
`conversation_refusals`. A client always writes as Chris and only the kinds `message` (needs `write`), `question`
(`ask`) and `answer` (`answer`); it cannot write notifications, approvals or Claude's text. `start_task`,
`approve` and `run_job` are checked by the code that does those things (`conversation.allowed(client, action)`).
SSH keys, memory edits and merges on `homelab` exist for no client: `ssh_key`, `memory_edit` and `merge_homelab` are in
`conversation.FORBIDDEN`, refused (and logged) first in `allowed()` whatever the config says, and dropped from any
permission list.

## Switches

The homelab page has two switches (section Discord): **Discord** as a whole and **Approvals from Discord**. They live
in the `kv` table (`switch:discord`, `switch:discord_approvals`; on unless set to `off`) and are read on every request,
so they need no restart or rebuild. With Discord off, the door refuses the `discord` client (403, not logged as a
refusal, so a reconnecting bot doesn't flood the log) and approvals are off too; entries keep being written and the
bot's cursor picks them up when it is switched on. With only approvals off, `conversation.allowed("discord",
"approve")` is false ("approvals from Discord are off"), and the bot answers that on its buttons. Other clients
(Jarvis) are not behind these switches. Both switches are on by default.

## The door (internal API)

Clients on the box use the inbox on loopback. The inbox refuses the box itself everywhere else; this is the one
exception, only for `/api/chat/entries`, only from `127.0.0.1`/`::1`, and with a token per client in
`/etc/homelab/chat-<client>-token` (create with `openssl rand -hex 32`, mode 0640, readable by the client's account).
The client `kitt-assist` is kitt's lookup run (`bin/homelab-kitt-door`, `docs/kitt.md` "Kitt as an assistant"); its
token is `root:inbox-runner` 0640 with a read ACL for `claude` (`scripts/21-inbox.sh`).

- `GET /api/chat/entries?after=<id>&limit=<n>`: entries with an id above `after`, oldest first; answers
  `{"entries": [...], "next": <id to pass next time>}`. Messages written while a client was away are still there.
- `GET /api/chat/stream`: the same entries as server-sent events (H-031); see "How the Discord bot receives entries".
- `POST /api/chat/entries` with `{"kind": "message", "text": "...", "ref": "task:12"}`: appends an entry.

- `GET /api/chat/state`: `{"discord": true, "discord_approvals": true}` for any authenticated client; `discord_approvals`
  is false when Discord is off. The same switch state is pushed on the stream below (`state` event).

Statuses: 401 unknown token, 403 refused (not permitted, or not loopback), 400 bad request. Inside the inbox use
`conversation.append(...)`, `conversation.read(after)`.

## How the Discord bot receives entries

The bot holds one connection to `GET /api/chat/stream` (loopback, bearer token of the client) and asks for no entries
while it is open. `backend/.../door/ChatStreams.java` writes each entry to it from the write itself, so an entry reaches
Discord within a second or two (a test checks 2 s). Events: `state` on connect and when a switch changes
(`{discord, discord_approvals, delivering, last}`), `entry` (the entry; its SSE `id` is the entry id), and a
`:keep-alive` comment every 10 s.

- **Cursor**: the id of the last entry delivered, in `cursor.json` in the bot's state directory (`Cursor` in
  `discord-bot/bot_relay.py`), saved after every delivered entry. The bot sends it as `Last-Event-ID` on each connect, so
  after a reconnect or a restart the server sends exactly the entries above it: none lost, none twice. If Discord
  refuses an entry the connection is dropped and reopened from the last delivered one.
- **First start**: no cursor, so no `Last-Event-ID`. The first `state` event's `last` becomes the cursor; history is not
  replayed. The bot's own echoes (`own_echo`) are skipped but still move the cursor.
- **Retry**: after a failed or ended connection the bot waits 1, 2, 4, 8, 16, then 30 s (the cap); a connection that
  delivered an event resets the delay to 1 s.
- **Dead connection**: nothing (not even a keep-alive) for 35 s drops the connection and opens a new one.
- **Switch off**: new connections are refused (403) and an open one gets `delivering: false` and no entries; they follow
  from the cursor when it is on again.
- The reconnect wait is the only timer in `discord-bot` that touches the inbox: with no connection there is nothing to
  push on. Tests: `tests/test_discord_bot.py` (`Relay`).

## Actions of a client (`POST /api/chat/action`)

`backend/.../door/ChatActions.java`, through the same door and token as the entries. The client names the action explicitly;
nothing classifies free text as a task or an approval (a message "approve H-016" is only a message). The one exception is
a plain message read for a home command (`message`, below). Body `{"action": ..., ...}`:

| action | fields | permission | does |
|---|---|---|---|
| `task` | `repo` (a repo or `auto`), `text` | `start_task` | queues a task through `storage.new_task`, the same row as the page, so same queue, limits, auto mode and PR; `tasks.source` = the client, shown on the task page and row |
| `answer` | `task`, `text` | `answer` | `queue.answer_task`, the code behind the page's answer form |
| `state` | | `read` | tasks running, waiting for Chris and queued |
| `jobs` / `run_job` | `job` | `read` / `run_job` | list jobs / run one now (`jobs.dispatch`, manual) |
| `research` | `question`, `mode` (`quick` default, or `deep`) | `research` | a read-only research run (`jobs.ask_research`, docs/jobs.md); the report comes back as a conversation entry; 429 with a message above the daily cap for Claude jobs |
| `message` | `text` | `ask` | a plain message: the local model reads it for a home command (see "Home commands" below). `{"handled": true, "reply": ...}` when it was one (done, or asked which); `{"handled": false}` when the client should answer from the private search; `home_off: true` when the local model is unavailable (then `reply` is the notice) |
| `ask` | `text` | `ask` | Claude's answer to a question with the whole conversation as context (quick answer, or a lookup in the conversation's session): `{"answered": true, "answer": ...}`, stored as an entry; `{"answered": false}` when Claude is off or gave none (ask the private search). Can take minutes (a lookup, Discord's lookup goes into the working session: `{"answered": true, "handed": true, "queued": false}` and the answer follows as an entry; `queued: true` while a run is busy, the message then waits until it ends, `docs/discord.md`) |
| `new_conversation` | | `write` | starts a fresh conversation (below); `{"conversation": {id, started, ...}}`. The Discord command `!new` (and `/new`) |
| `drafts` | | `read` | draft briefs |
| `approve` | `brief`, `mode` (`build` or `without-me`) | `approve` | step one: a pending approval and a `confirm` token |
| `confirm` | `confirm` | `approve` | step two: approves and starts the build |

**Daily cap.** `tasks_per_day` on the client in `config/clients.json`, else `CLIENT_TASKS_PER_DAY` in
`config/inbox.conf` (10). It counts the tasks and builds with that client as `source` since local midnight
(`JOB_TIMEZONE`); page tasks and job runs don't count. Above it: 429 with "daily limit reached ... nothing was
started". Checked again at confirm.

**Two-step approval.** `approve` only inserts a row in `approvals` (random token, client, brief, mode, expiry
`CONFIRM_TTL_SECONDS`, default 300) and writes an `approval_request` entry (the token is not in it: only the asking
client gets it). Only `confirm` with that token approves. It must be unexpired, unused and from the same client (one
use, claimed atomically); permission, the Discord switches, the cap and "still a draft" are checked again then. The
brief's commit says "approved from discord by Chris" (and ", build without me"), the build task has `source`
`discord` and its page says it was approved there, an `approval` entry is written and ntfy gets a notification.
Statuses: 403 refused (permission, switches, forbidden), 404 unknown token or task, 409 not possible now, 410
expired or used token, 429 cap.

## Home commands (H-019)

H-016's rule that no model classifies free text or acts on its own still holds for tasks and approvals. For the home it is
amended (Chris's choice of 2026-11-13): a model reads every plain message from kitt and Discord first. Which one is the
switch "Kitt uses Claude" on the homelab page (on by default since 2026-12-09: Claude with `ANSWER_MODEL`, Haiku; off: the
local model), see `docs/kitt.md`, "Which model answers". Below, "the model" is whichever is chosen.

- **A home command** (for example "lights red", "movie scene", "lampen rood", "zet de film scene aan") is carried out
  through the home service (`docs/home.md`) with the client's own name (`kitt` or `discord`), so the picked list, the
  client's home permission and the action log apply as always. The reply says exactly what was done to which items
  ("Set Living room lights to red.", "Started scene Movie.", "Turned automation Night mode off.") and is written to the
  conversation (kitt: an `answer` entry; Discord: a `message` entry, which its relay does not repeat). No search runs.
- **Anything else** is answered from the private search as in H-016. A question that only mentions lights or the home
  ("why did the lights brief get parked?") changes nothing and goes there.
- **Unclear or more than one item**: the reply asks which one ("Which one do you mean: Desk lamp, Sofa lamp? Nothing was
  changed.") and nothing changes. With several items of a kind (two lights), the message must hold a word that tells the
  chosen one from the others (a word of its name or area); otherwise the box asks, whatever the model chose.
- **Home control off** for the client (`home` in `config/clients.json` or its switch): the reply is "Home control is off."
  and the refused action is logged.
- **Model unavailable** (Claude gives no answer, or Ollama is down or too slow, `HOME_INTENT_TIMEOUT`): the reply says
  "Home commands are off for now: the model is not available. Nothing was changed." and the message is still answered from the search.
- With nothing ticked, or Home Assistant unreachable, there are no items to choose from: the model is not asked and the
  message goes straight to the search.

**What the model may do.** The chosen model interprets (`home/HomeIntent.java`; `OllamaModel.java`: Ollama's `/api/chat`
on loopback, `HOME_INTENT_MODEL`, default `LLM_MODEL`; or `ClaudeIntentModel.java`: Claude without tools, `ANSWER_MODEL`).
It gets the ticked items (id, name, kind, area; sensors left out) and the message, and answers one JSON object:
`command` (item, action, and a value or colour name), `ask` (candidate ids) or `none`. The box validates that answer
before anything is called: the item must be a ticked one, the action one of the fixed set for its kind (light on, off,
brightness 0 to 100, colour from a table of English and Dutch colour names; switch on, off; scene start; automation on, off,
run), a missing or wrong value or colour becomes a question. Output that does not parse, or has an unknown `result`, is "not a
home command". The model never writes rgb numbers or entity ids the box did not give it.

**Test phrases.** `backend/src/test/resources/home/intent-phrases.json` holds the recorded set: for every phrase the answer
the local model gave when it was recorded and what must come of it (one Home Assistant call, a question, or nothing). It
covers English and Dutch commands, ambiguous messages and questions about the home. `HomeIntentPhrasesTest` replays the
recorded answers through the validation and the real home service on every build. Add a phrase whenever a wrong result is
found. To check the real model (and re-record) on the box: `HOME_INTENT_LIVE=1 HOME_INTENT_RECORD=<file> ./mvnw test
-Dtest='HomeIntentPhrasesTest#theLocalModelPassesThePhrases'`; it prints the delay per message.

**Delay.** Reading every message first adds the local model's time to every search answer. Measured on the laptop
(GTX 1050, llama3.1:8b, Ollama warm, 2026-12-01, 32 phrases): a message that is not a home command takes 2.0 to 2.8 s (median 2.2 s)
to be read, a command 3.7 to 6.2 s (median 4.8 s over the whole set); the first call after Ollama has been idle also loads the
model (about 17 s). That is **above about 2 seconds**, so Chris decides whether home commands need a leading word such as
"home". None is required now.

## Does scrubbing and storing slow a notification down?

Measured with `python3 -m unittest tests.test_inbox_conversation.Speed` (200 notifications of about 100 characters, on
the box, 2026-11-14; ntfy replaced by a log line, so these are the added cost only):

| | median | p95 |
|---|---|---|
| `notify()` with conversation entry | 8.1-8.4 ms | 14 ms |
| `notify()` without (log line only) | 0.01 ms | 0.01 ms |

Scrubbing alone takes 0.08 ms for 1000 characters; the rest is the SQLite write (open, commit to disk). Against the
ntfy POST itself (an HTTP call with a 10 s timeout) and notifications that come a few times per task, 8 ms is not
noticeable, so nothing is made asynchronous. The test fails if the added median exceeds 50 ms.

The Discord bot, a client of this conversation: `docs/discord.md`. Kitt, the cockpit app, is a client too, with its own
door (no token; recognised by its service account) and a switch on the homelab page: `docs/kitt.md`.
