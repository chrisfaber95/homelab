# Kitt on the box (H-018)

Kitt (`chrisfaber95/kitt`, private) is the OpenJarvis frontend in the dark and blue KITT colours: chat, agents, dashboard,
logs and an approval bell for the box, in one app. It keeps no data of its own. The app and its adapter are in that repo
(`docs/adapter.md` there); this page is the homelab side.

## Parts

| Part | Where | What |
|---|---|---|
| Adapter + built app | repo `kitt`, `service` line in `config/repos.conf`, unit `deploy/kitt.service` (`homelab-app-kitt`) | `npm ci`, `npm run build`, `npm start`; listens on **127.0.0.1:8122** (`KITT_HOST`, `KITT_PORT`), never on a wildcard. Nothing to back up. |
| Gate | `backend/.../door/KittGate.java`, `KITT_GATE_*` in `config/inbox.conf` | The tailnet listener: **100.85.70.34:8121**, served over **HTTPS** (`https://homelab.tail4eb878.ts.net:8121`, `KITT_GATE_TLS_DIR`). Forwards to the adapter. |
| Certificate | `bin/homelab-kitt-cert`, `systemd/homelab-kitt-cert.{service,timer}`, `scripts/32-kitt-cert.sh`, `changes/0015-kitt-https` | The Tailscale certificate the gate serves, in `/var/lib/homelab-kitt-cert`, renewed by a daily timer. |
| Door | `backend/.../door/KittDoor.java`, `KittDoorFilter.java`; who calls: `KittIdentity`, what it may do: `KittAccess`, the routes per area: `*Routes.java` | What the adapter calls on the inbox (loopback, `KITT_BOX_URL`). |
| Permissions | `kitt` in `config/clients.json` | What the app may do. |
| Switch | the Kitt block on the homelab page | Off: the app shows itself as disconnected. |

## Who gets an answer

The same rule as the homelab page (`Access.allowed`): only Chris's own devices on the tailnet. The gate does the check
on the peer address with `tailscale whois`; another tailnet user, the LAN (a request to the LAN address is refused or not
answered, since the gate binds only the Tailscale address) and the box itself get a 403. The adapter listens on loopback
only, so there is no way round the gate. `bin/homelab-exposure` checks this: the unit binds loopback, the gate address
is the Tailscale address, the gate runs `Access.allowed`, `ufw` opens 8100-8199 on `tailscale0` only, and live that 8121
listens on the Tailscale address only and 8122 on loopback only, that the gate serves HTTPS with the renewal timer in place (`exposure:kitt:https`), and live that plain HTTP on 8121 gets no answer (`exposure:live:kitt-http`). No `tailscale serve`, no funnel.

The gate removes any `Tailscale-User-*`, `X-Homelab-Client` and `X-Kitt-Gate` header the caller sent and sets
`Tailscale-User-Login` to the owner (and `Tailscale-User-Name` to the device), because the adapter passes these on to the
inbox.

The gate passes the browser's `Host` on unchanged. The adapter refuses a POST whose `Origin` is not its `Host` (403
`wrong origin`), so with the JDK client's own `Host` (`127.0.0.1:8122`) every POST from the app failed ("Not sent (403)"
on a task). The JDK only lets the gate set `Host` with `jdk.httpclient.allowRestrictedHeaders=host`, which
`InboxBackendApplication.main` sets before anything else (and the test run in `pom.xml`); without it the gate logs a
warning at start.

### The gate secret

The adapter listens on loopback, and anything that reaches it with a `Tailscale-User-Login` header is passed to the door
as kitt's own call. So that only the gate gets through and not another local account, the gate sends a secret in
`X-Kitt-Gate` and kitt refuses every request without it (the kitt repo, `server/`).

- `/etc/homelab/kitt-gate-secret`, 64 hex characters, `root:inbox-runner` 0640. Written once by `scripts/18-projects.sh`
  (before it installs kitt's unit) and never replaced; `scripts/27-backend.sh` gives `inbox-runner` read access.
- The gate (`KITT_GATE_SECRET_FILE` in `config/inbox.conf`) reads it on every request; a missing file is logged once and
  nothing is sent.
- Kitt gets it with `LoadCredential=gate-secret:...` in `deploy/kitt.service`, as `$CREDENTIALS_DIRECTORY/gate-secret`,
  readable by its DynamicUser only. Kitt checks the header only when that credential is there.
- New secret: `sudo rm /etc/homelab/kitt-gate-secret`, run `scripts/18-projects.sh` and `scripts/27-backend.sh` again,
  then `sudo systemctl restart homelab-app-kitt` (the gate reads the new file at its next request).

## The door

The inbox refuses the box itself everywhere except `/api/chat/*` (with a token). Kitt's adapter has no token, so its
door is recognised differently, and every call must pass all three checks (`kitt.identify`):

1. header `X-Homelab-Client: kitt`;
2. the connection is owned by the user of `homelab-app-kitt` (a DynamicUser, `KITT_ACCOUNT` in `inbox.conf`), read from
   the kernel's socket table (`/proc/net/tcp`), so another local account cannot pretend to be kitt;
3. `Tailscale-User-Login` is the owner of the tailnet: a call that did not pass the gate has none.

Routes (anything else is a 404; there is no route for SSH keys, memory edits, merges, or creating, editing or deleting
a job). A body over 64 KB is refused with 413 (a recording: 8 MB):

The contract of every route, with the shape of its answers, is `backend/openapi.yaml` (`x-access: kitt door`); the table is
a summary. A route is added to the list of its area (`door/*Routes.java`, `VoiceDoor`, `KittStreams.PATHS`), to that file and, with the
permission it asks for, to `KittPermissionsTest`: `DoorContractTest` and that test fail when one lacks it.

| Route | Needs | Does |
|---|---|---|
| `GET /api/clients/kitt` | | `{enabled, permissions: {chat, jobs, approvals, usage, logs}}`; all false while the switch is off |
| `GET /api/conversations`, `GET /api/conversations/<id>`, `POST /api/conversations/new` | read / read / write | the continued conversations (H-037, `docs/conversation.md`, "Continued conversations"): the current one with its start time, the ended ones and their messages, and the New conversation control |
| `GET /api/conversation?after=` | read | entries as kitt shows them (`message` from Chris becomes `question`, or `task` when it started a task or job; the inbox itself and ntfy show as `box`) |
| `POST /api/conversation` `{kind, text}` | `ask` / `start_task` | a question is stored; the local model first reads it for a home command (`docs/conversation.md`, "Home commands"), and if it is one the reply is the answer, else the private search answers (the answer is an entry too, `client` kitt); a task is queued by `chat.start_task` on repo `auto`, like Discord's button, with source `kitt` and the daily cap |
| `GET /api/logs`, `GET /api/logs/<id>?from=` | read | recent tasks and job runs; the log of one (`t<task>`, `r<run>`) from a position |
| `GET /api/approvals` | read | draft briefs, with the date they became a draft on main, and tasks waiting for an answer (the bell) |
| `POST /api/approvals/<brief>` `{decision}` | `approve` | `approve` or `approve_unattended`: the two steps of Discord's approval run in one call (the app has asked for its confirm), so the brief's commit says "approved from kitt by Chris", the task has source `kitt`, an `approval` entry is written and ntfy gets a notification. `deny` is not offered. |
| `GET /api/jobs` | read | a card per job: schedule, model, delivery, last result, next run, paused |
| `POST /api/jobs/<name>/run\|pause\|resume` | `run_job` | what the Jobs tab does (pause and resume commit to the jobs branch, so the page shows them too) |
| `GET /api/health` | read | the monitor's checks |
| `GET /api/own` | read | kitt's own actions (H-036): `{enabled, switch, presence_entities, dark: {mode, time}, setup_done, usage_limit, may_start_tasks}`, read live |
| `GET /api/kitt/acts-on-its-own` | read | `{enabled}`: the switch, read live (the route kitt's act loop calls; same value as `GET /api/own`) |
| `GET /api/kitt/own-setup` | read | `{presence_entities, after_dark: {mode, time} \| null}`; `after_dark` is null until the first-time setup was saved |
| `GET /api/announcements/state` | read | H-035's rules now: `{speaks_up, quiet_active, in_quiet_hours, spoken_today, daily_cap}` |
| `POST /api/announcements/own` `{text: {en, nl}, spoken, channel: kitt\|discord, offers: [{id, label}], entry, test?}` | write | posts the after-the-fact message of an action kitt took on its own: `kitt` goes down the announcement stream, spoken only if asked and voice is on and quiet control, quiet hours and the daily cap allow (the box checks again); `discord` is a conversation entry the Discord bot posts. `test: true` (post-deploy check) is shown on the stream only. Answers `{id, target, spoken}`. Offers `acting-undo:<entry>` and `acting-stop:<entry>` are answered by kitt itself; Discord buttons for them are not wired in the bot |
| `GET /api/own/limit` | read | what the box knows of the Claude usage limit: `{state, reached, known, resets_at, since, source}` (`docs/inbox-backend.md`, "The Claude usage limit") |
| `POST /api/own/limit/check` | write | the same, after one tiny Claude call when no recent answer says how it is |
| `POST /api/own/setup` `{presence_entities?, dark_mode?, dark_time?}` | write | stores the setup values named in the body (kitt applies a better value Chris said yes to); `enabled` or `switch` in the body is refused with 403 |

Usage (requests per backend, share local, Claude runs avoided) is not here: the adapter reads the router's
`GET /v1/usage` itself, so the numbers equal the router's own.

## Acts on its own: the box side (H-036)

The act loop itself lives in kitt; the box keeps the settings and the status it reads:

- **The switch "Kitt acts on its own"** (`own:enabled` in `kv`, the Kitt acts on its own card of the homelab page).
  It is off unless the string `on` is stored: a missing row, a new database or a rebuild leave it off, and no script,
  change or unit mentions it (`tests/test_kitt_acts_switch.py`). Only `POST /discord/kitt_acts/on` turns it on, from the
  page; kitt's door can read it and cannot set it. It stays off while H-036 is built (Chris, 2026-12-08) and may go on
  once all the build's tasks are merged and the deployed check passes. Kitt reads it on every call (`GET /api/own`,
  `enabled`), so no restart is needed. `enabled` is also false while the `kitt` switch is off; `switch` is the stored
  value, so what Chris chose survives. Off means acting on nothing, but learned permissions stay.
- **The first-time setup** (same card): which Home Assistant entities mean "Chris is home" (1 to 10 of `person`,
  `device_tracker`, presence or occupancy `binary_sensor`, `input_boolean`, picked from what Home Assistant offers) and
  what "after dark" means: `sunset` (default) or a set time (`dark_time`, `HH:mm`, 20:00 until set). Stored as
  `own:presence_entities`, `own:dark_mode`, `own:dark_time`. `setup_done` is true once presence and dark were both saved.
  Kitt reads them from `GET /api/own` and writes them with `POST /api/own/setup`.
- **The usage limit**: `usage_limit` in `GET /api/own` (and `GET /api/own/limit`) is what every Claude run on
  the box reported (`docs/inbox-backend.md`, "The Claude usage limit"); `may_start_tasks` is false while it is reached.
  When nothing is known, `state` is `unknown` and `reached` is null, not false. That does not stop a start: the start
  is what finds out.

### Own actions on the box: unit, env vars and the post-deploy check (H-036)

`deploy/kitt.service` gained: `StateDirectory=kitt` and `KITT_STATE_FILE=%S/kitt/state.json` (the one file with permissions, rules,
learned yeses and the action log; `/var/lib/private/kitt` in `config/backup.list`), `KITT_CLAUDE_BIN=claude` (reads a typed or spoken
rule; Chris's own subscription, never an API key, kitt strips every `ANTHROPIC_*` and `*_API_KEY` variable) and
`KITT_BOX_TIMEOUT_MS=10000`. `KITT_BOX_URL` and `KITT_ROUTER_URL` (the router's `GET /v1/limit`) were there already; kitt reads the
switch, the presence and after-dark setup and the limit through the door (`GET /api/own`, client `kitt`, `docs/kitt.md` above), and no
new port or tailnet rule is needed. **Manual step:** the claude CLI must be installed where the unit's `DynamicUser` can run it
(`KITT_CLAUDE_BIN` in `/etc/kitt/env` can point at it) and logged in on Chris's subscription; until then rules typed to kitt are
answered with a question back, nothing breaks.

**No deploy step turns the switch on.** `own:enabled` is written only by `POST /discord/kitt_acts/on` from the homelab page; the
unit, `scripts/` and `changes/` never mention it (`tests/test_kitt_acts_switch.py`), and the check below only reads it.

**Post-deploy check of own actions.** `bin/homelab-voice-check` call 5 runs after every homelab and kitt deploy (same request file,
`docs/voice.md`) and shows in `homelab-health` as `voice`. It calls kitt's adapter on loopback (`127.0.0.1:8122`, gate secret
`/etc/homelab/kitt-gate-secret`, root only), through a test-only scope that works while the real switch is off:

| Call | Must give |
|---|---|
| `POST /v1/acting/selftest {id, event: "build_failed"}` | 200 `{actions: 1, announcements: 1, log_entries: 1}`: kitt stores a test permission that matches only that fake event, runs it through the act loop with a stand-in runner (nothing is retried), and posts a test announcement (not spoken, not counted, not sent to Discord) |
| `GET /v1/acting/log` | exactly one entry with `test: true` and `event` = the id |
| `DELETE /v1/acting/selftest/<id>` | 200 (404 when nothing was made); afterwards the log has no test entry for the id |
| `GET /api/own` as kitt, before and after | `enabled` and `switch` unchanged |

Names in the result: `own-actions`, `own-announcements`, `own-log_entries`, `own-log`, `own-cleanup`, `own-switch`. A kitt without the
test scope answers 404 and the check fails with that message, so a kitt deploy without it shows up. **That scope is kitt's to build**
(`/v1/acting/selftest` does not exist in kitt yet; this repo cannot add it); until it lands the `voice` health check is FAIL on `own-actions`. `VOICE_CHECK_OWN=0` skips the call.
Tests: `tests/test_own_check.py`.

## Permissions

`config/clients.json`, client `kitt`, read on every call (no restart). A screen is on when the client has all of its
permissions: **chat** = read, write, ask; **jobs** = read, run_job; **approvals** = approve; **usage** and **logs** =
read. `start_task` lets a task be started from the chat; `tasks_per_day` caps tasks and builds started from kitt.

- Take `approve` out: the bell still lists, its buttons say approvals are off, and the door answers 403 "approvals from
  kitt are off".
- Switch Kitt off on the homelab page: every door call except the state is refused, the state says `enabled: false`,
  and the app shows it is disconnected.

## Home

Kitt's Home screen (H-019) talks to the box's home service (`docs/home.md`) on the same loopback address as the rest of the
door (`KITT_BOX_URL`), and names itself `kitt` (`KITT_CLIENT_ID`). The unit has no new variable, no Home Assistant token
and no new port: Home Assistant is reached only by the inbox, with its own token in `/etc/homelab/home-token`.

The picked list is kept by the box (`/var/lib/homelab-inbox/home/picked.json`). The unit has no `StateDirectory`, only a
`RuntimeDirectory` for `HOME`, so wiping and redeploying kitt (`homelab-app-kitt`) removes nothing about the home: Home
shows the same items afterwards. Home control for kitt is the `home` flag of client `kitt` in `config/clients.json` and the
switch on the homelab page (`docs/home.md`).

The door passes these Home routes on to the home service (H-032), after the same gate check as every other kitt route
(client header, kitt's service account, Chris's identity from the gate; anything else is a 403):

| Call | What it does |
|---|---|
| `GET /api/home/state` | the ticked items and the header; with kitt's home switch off it still answers, with `home_control: false` and `home_control_message` |
| `GET /api/home/items` | edit mode: everything pickable by area, with the ticks |
| `POST /api/home/pick` `{item, shown, card}` | ticks or unticks an item |
| `POST /api/home/action` `{item, action, value \| rgb}` | switch a light, start a scene, turn an automation off or on, run it now |

Every one of these is made as client `kitt`, whatever `client` the caller puts in the query or body (it is ignored). With the
switch off an action is refused ("home control is off"); an action on an unticked item is refused and logged as from `kitt`
(`actions.jsonl`). The ticks are the home service's own stored choice (`picked.json`), the one the homelab page's edit
mode uses, so ticking in one shows in the other after a reload. The door has no route for the switch itself: that stays
on the homelab page.

## Live streams

Five server-sent event streams (H-032, H-040), next to the routes above, all `GET` with `Content-Type: text/event-stream`:
`/api/home/stream`, `/api/chat/stream`, `/api/logs/stream`, `/api/sessions/stream` and `/api/jobs/stream` (`KittStreams`; the
last two feed the Sessions and Jobs tabs of the Agents page, frames in `docs/kitt-sessions.md`). They are behind the same check as every
other kitt route (`X-Homelab-Client: kitt`, kitt's service account, the gate's `Tailscale-User-Login`): a call without
the owner identity or from another account gets the same 403 as a normal route, not a stream. The chat and logs streams
also need kitt's `read` permission and the kitt switch on (else 403 with the reason). Home's stream is served as client
`kitt` like the Home routes: with kitt's home switch off it still streams the state, with `home_control: false`.

Contract kitt relies on:

- On every connect, the first event is `snapshot`, with the full current state in the same JSON shape the matching
  route returns: Home's picked items with home-control state (`GET /api/home/state`), the recent chat messages
  (`GET /api/conversation`: `{entries, cursor}`, the last 200), the recent log lines (a chunk of `GET /api/logs/<key>`:
  `{lines, next, state}`, the last 200 lines, plus `log`, the key). This lets a reconnecting client catch up on anything
  it missed, so a reconnect loses nothing; the stream keeps no history and ignores `Last-Event-ID`.
- After that, `update` events push each change as it happens, each in the shape of one item of the matching route:
  a Home item whose state changed (an entry of `items`, including a light switched in Home Assistant's own page); a new
  chat message (one entry of `entries`, including one written in Discord; its `id` is the SSE `id`); a new log line
  (`{log, line}`, the line as a string in the format of `lines`). The chat stream also carries the working session's run state (H-041): `working:
  {state, busy, paused, resets_at}` in its `snapshot` and an `update {working}` whenever it changes (`docs/kitt-work.md`), and in the same way the idea run's state (H-038): `idea:
  {running, idea}`, exactly the answer of `GET /api/idea`, in its `snapshot` and an `update {idea}` when a run starts, is stopped, is
  done, is cut short or fails. If something changes that is not one item (Home
  Assistant unreachable or back, kitt's home switch, an item ticked or unticked) Home's stream sends a new `snapshot`
  instead: a client replaces everything it has when it gets one.
- The announcement stream (`/api/announcements/stream`, `docs/announcer.md`), which every tab of kitt holds open, also carries
  what each tab shows whatever its screen (R14, `TabStatus`): `client` (the answer of `GET /api/clients/kitt`) and `approvals` (the
  items of `GET /api/approvals`), both in the `snapshot` and one of them in an `update` when it differs. They are read again when
  a switch, a task or a brief's status changes and when the box sees a new draft brief. What has no such event (an edit of
  `config/clients.json`, a brief whose status is changed in the product repo by hand) shows with the next of these or after a
  reconnect; `streams`, `conversation` and `voice` in `client` are as of that moment. When kitt is switched off the tab gets
  `client` with `enabled: false` and the stream ends.
- A comment line (`: keep-alive`) is sent every 10 seconds (`push.keep-alive-seconds`, never more than 20), so a stream
  stays open for at least 10 minutes without updates. The first frame is `retry: 3000`, so browsers reconnect after 3 s.
- Updates reach the stream within 2 seconds of the change on the box: Home Assistant's own change feed
  (`HomeFeed`, its websocket, debounced 100 ms) and the inbox's change bus; nothing polls.

`/api/logs/stream?log=<key>` follows one log (`t12`, `r7`); without `log` it follows the newest one at connect time, and
the `snapshot` says which (`log`). To follow another log, reconnect with its key.

Cleanup: when the client disconnects (or a write fails, found at the latest by the next heartbeat) the stream, its
Home listener and, when it was the last one, the Home Assistant websocket are freed. `GET /api/clients/kitt` reports
`streams`, the number of open kitt streams, and the journal logs `kitt stream <kind> opened|closed (<n> open)`.

### Through the gate

The gate (`KittGate`) is a plain relay, not a buffering reverse proxy, so streams need no extra setting on the box; there is
no nginx or Caddy in front of it and no `tailscale serve`. What it does for `text/event-stream`:

- It forwards the response body in 8 KiB reads and flushes after every read, so a frame reaches the browser as soon as the
  adapter writes it (a gate test checks that a frame written after a quiet gap still arrives).
- It sets `Connection: close` and sends no `Content-Length`, so the body is streamed until either side closes.
- **Time limits:** the gate has no limit on how long a connection stays open. Its only timeout is `HEADERS_TIMEOUT`, 300 s
  for kitt to answer with its response headers; a stream sends its headers at once, so the timeout never applies to a quiet
  stream. The JDK HTTP server in the gate has no request or response time limit configured, and the adapter's `heartbeat`
  comment (every 10 s) keeps any other hop in between busy. A stream with only heartbeats therefore stays open for at
  least 10 minutes and keeps delivering afterwards.
- When the browser leaves, the gate notices at the next write (at the latest the next heartbeat, 10 s) and closes its
  connection to kitt, which closes the stream on the box.
- If kitt or the inbox restarts, the open streams end. The kitt app reconnects with backoff and the first event of the new
  stream is a `snapshot`, so nothing is lost.

Checked against kitt's merged PRs (`docs/deploy.md` and `docs/adapter.md` in the kitt repo): the adapter passes the box's
streams through as `/v1/home/stream`, `/v1/chat/stream` and `/v1/logs/stream` (the browser only talks to kitt; the Sessions and
Jobs tabs (H-040) use the same pass-through for `/api/sessions/stream` and `/api/jobs/stream`: the gate relays any path, so nothing
in the gate is path-specific. Check in kitt's adapter that these two are passed through unbuffered like the others), sets
`X-Accel-Buffering: no`, does not compress, and has no overall timeout on an open stream (`KITT_BOX_TIMEOUT_MS`, 10 s,
only bounds the wait for the first answer). Its older `/v1/conversation/stream` and `/v1/logs/:id/stream` still poll the
box every `KITT_POLL_MS` (default 1500, optional in `/etc/kitt/env`; the unit does not set it) and use ordinary door
routes. Kitt's `docs/deploy.md` still names `bin/homelab_inbox/gate.py` for the gate: that Python gate is gone, the gate is
`KittGate.java`.

For the Sessions and Jobs tabs (H-040) the deployment is unchanged: `config/repos.conf` keeps the one `kitt` `service` line (one
`npm ci` and `npm run build`, the adapter serves the built UI), `deploy/kitt.service` takes host and port from `KITT_HOST` and
`KITT_PORT` and needs no new variable, port or state directory (run records are the box backend's, `docs/kitt-runs.md`), and
`config/services.conf` links `https://homelab.tail4eb878.ts.net:8121`, the gate. Streams use the same address and port
as every other kitt call, and `bin/homelab-exposure` still sees the same listeners.

### How many streams are open

- From kitt's door: `GET /api/clients/kitt` returns `streams`, the number of open kitt streams (it needs the door's
  identity, so it is the call the app itself makes).
- In the inbox journal (root or a user in `adm`): `journalctl -u homelab-inbox-backend | grep 'kitt stream'`; each line
  ends with the count, for example `kitt stream home closed (2 open)`.
- Open connections on the gate, from the box (the gate sends `Connection: close`, so almost every long connection is a
  stream): `ss -Htn state established '( sport = :8121 )' | wc -l`. Adapter side: the same with `sport = :8122`.

After closing a kitt screen in the browser the count goes down within 10 s (the next heartbeat).

## HTTPS

Browsers only open the microphone on HTTPS, so the gate speaks TLS itself (H-033). There is no `tailscale serve`, nginx or
Caddy in front of it.

- **Address:** `https://homelab.tail4eb878.ts.net:8121` (the tailnet name, because the certificate is for that name; `https://homelab:8121`
  gives a name mismatch). 8121 is the gate's own port, inside the `8100:8199` ufw rule on `tailscale0`: never a Funnel port
  (443, 8443, 10000), and Funnel stays off for it (`exposure:kitt:no-funnel`).
- **The old HTTP address no longer answers.** A plain `http://` request to 8121 is not a TLS handshake, so the connection is
  dropped. With `KITT_GATE_TLS_DIR` set the gate never serves HTTP: if the certificate is missing or unusable it does not
  listen at all (and retries every 30 s), so kitt is down rather than open.
- **Who:** unchanged. The owner check (`Access.allowed`, Chris's own devices only) runs on every request after the TLS
  handshake; another tailnet user, the LAN and the box itself still get a 403 (or no connection for the LAN).
- **The certificate** comes from `tailscale cert` for the node's tailnet name (a Let's Encrypt certificate issued through
  Tailscale, 90 days). It lives in `/var/lib/homelab-kitt-cert/` (`fullchain.pem`, `key.pem` as PKCS#8; the directory is
  `root:inbox-runner` 0750 and the files 0640, so only the backend can read them). `bin/homelab-kitt-cert` writes them.

### How the certificate renews

1. `homelab-kitt-cert.timer` starts `homelab-kitt-cert.service` every day at 04:20 (up to 30 min random delay,
   `Persistent=true`, so a run missed while the box was off happens at the next boot).
2. The service runs `bin/homelab-kitt-cert` as root. `tailscale cert` returns the cached certificate and asks for a new
   one only when the current one is near expiry, so most runs change nothing. The script checks that the key matches the
   certificate and that the certificate is valid for at least another day, converts the key to PKCS#8, and replaces the
   files only if their content changed.
3. The gate checks the modification time of the two files every hour and loads a changed pair into its running TLS
   configuration (`kitt gate: loaded the renewed certificate` in the journal). No restart; open connections go on, new
   ones get the new certificate. A new file that cannot be read is logged and the old certificate stays in use.
4. If renewal fails (Tailscale unreachable, HTTPS Certificates switched off), the service fails and the old certificate
   keeps working until it expires; `systemctl status homelab-kitt-cert.service` and `journalctl -u homelab-kitt-cert`
   show why. Renew by hand: `sudo systemctl start homelab-kitt-cert.service`.

Check the dates: `sudo openssl x509 -in /var/lib/homelab-kitt-cert/fullchain.pem -noout -enddate`; the timer:
`systemctl list-timers homelab-kitt-cert.timer`.

**One manual step:** "HTTPS Certificates" must be on for the tailnet (Tailscale admin console, DNS page;
`tailscale status --json | jq .CertDomains` must not be `null`). Switching it on publishes the node name in the public
Certificate Transparency logs (no other change in who can reach anything). Without it `scripts/32-kitt-cert.sh` and
`changes/0015-kitt-https` fail and say so; run `sudo bash /var/lib/homelab/repo/scripts/32-kitt-cert.sh` again afterwards.

## Voice

Voice turns, their routes, settings and progress events (`event: voice` on the chat stream) are in `docs/voice.md`
("The voice turn (backend)"). A recording reaches the door through the gate, whose request body limit is 5 MiB (a voice upload is at most 4 MB).
The voice-state call passes the same peer check as every kitt call (client header, kitt's service account as the
owner of the connection, the owner's login from the gate); any other account gets 403 `refused: not from kitt's service
account`. The same check guards the voice list and samples (`GET /api/voice/voices`, `/api/voice/voices/<id>/sample`), which
exist so the deployed voice check reaches them as kitt's account; the front door gets no loopback exemption. `GET /api/voice`
is only the homelab page's voice list; it is not on kitt's door and does not return the voice state.

## Can it write to the second brain's inbox? (H-037)

`/srv/obsidian/second-brain/raw/inbox` is `drwxrwsr-x claude:obsidian`. The backend runs as `inbox-runner`, and
`scripts/21-inbox.sh` puts that account in group `obsidian` (Chris's choice, 2026-12-12), so it can create the notes. The
task account `inbox` never joins: the script checks that. Group `obsidian` covers the whole vault, so the backend's own rule
(`ConversationSummaries` only ever creates one new file in `raw/inbox/`, `CREATE_NEW`, never overwriting) is what keeps it
to that folder.

The unit `systemd/homelab-inbox-backend.service` does not narrow the file system, so the group is the only gate.

The running backend sees the new group only after a restart (`scripts/27-backend.sh` restarts it when no task is running).
At every start, and after every ended conversation, it writes the summaries that were `kept` (only in the box's own store)
to the inbox, so the ones from before the access are not lost; Claude is not asked again. Check: the homelab page shows
"waiting" or "processed" instead of "kept on the box only", and the journal has `summary note(s) that were kept on the box
are now in the second brain's inbox`.

## After a rebuild

Merge, then `18-projects.sh` installs the unit and `21-inbox.sh` the inbox (both run by `homelab-admin` after a merge,
`# homelab-rerun`). Nothing is created by hand; kitt's state file (`/var/lib/kitt`) is in the backup. If the gate cannot bind yet (Tailscale
not up), the inbox logs it and tries again every 30 s.

`changes/0015-kitt-https` runs `scripts/32-kitt-cert.sh` (certificate and timer; a new script has no baseline, so
`homelab-admin` would not run it by itself). It needs "HTTPS Certificates" on for the tailnet (see "HTTPS").

Check: `homelab-deploy status` shows kitt; `https://homelab.tail4eb878.ts.net:8121` opens from a device of yours;
`curl http://100.85.70.34:8121/` gets no answer; a request from the LAN address or from another tailnet user gets no
answer or a 403; `bin/homelab-exposure` passes.

## Which model answers

The switch **Kitt uses Claude** on the kitt card of the homelab page (`kitt_claude`, `switch:kitt_claude` in `kv`) chooses
the model. It is **on by default** (2026-12-09, Chris's choice): on the laptop (7th gen i7, GTX 1050 Mobile 2 GB) the
local model was too slow and made big mistakes. It is read on every message, so no restart is needed.

| | On: Claude (default) | Off: local |
|---|---|---|
| Reading a message for a home command (`docs/conversation.md`, "Home commands") | Claude, `ClaudeIntentModel` | Ollama, `OllamaModel` (`HOME_INTENT_*`) |
| Answering a typed question that is not a home command | Claude, `ClaudeVoiceAnswerer`: the quick answer from notes (box status, tasks, draft briefs, the private search's ranked results), or a lookup run (below); no answer means the private search answers | the private search's own answer |
| Spoken answers (voice turns) | Claude, quick answer or lookup run | Claude (there is no local voice answerer) |

- The Claude model is `ANSWER_MODEL` in `config/inbox.conf` (`claude-haiku-5-5`): `homelab-inbox-task answer r<id>`,
  started by `runner/route.py <id> answer`. The router, planner and reviewer keep their own models. `FALLBACK_MODEL`
  applies to it too.
- The home-command switch is box-wide: it also decides which model reads Discord's plain messages. Claude's answer goes
  through the same validation as the local model's (only ticked items, only the fixed actions), so it cannot choose
  anything the local model could not.
- Measured on the box, 2026-12-09: a tiny Haiku call through `claude -p` took 1.9 to 2.3 s, the same order as a warm
  Ollama call (1.1 to 2.1 s); with the real prompt the local model is slower (`docs/conversation.md`, "Delay").
- Nothing of the local setup is removed: switch it off to go back, e.g. once the desktop (i7-4790K, GTX 1080 8 GB)
  runs the box.
- Claude calls count against Chris's Claude usage. The ids of the home-command calls are `share/r800000` and up.

## Routing: quick answer, lookup run, idea run (H-038)

`voice/IntentRouter` decides the route for a message that is not a home command, typed or spoken (a transcript). **The
model decides, always** (Chris's choice, 2026-12-15): the quick answer's model answers in words (quick answer), `LOOKUP`
(lookup run) or `IDEA` (idea run: open, creative or research questions); factual box questions and orders to act are
never `IDEA`.

Fixed word patterns never decide; they are hints in the model's prompt and the fallback when the model call fails or its
reply is not understood:
- **Trigger words** ("brainstorm", "think freely", "brainstormen", "denk vrij"): a hint line in the quick answer's prompt
  ("usually asks for an idea run, unless he says not to"). The model can overrule it ("don't brainstorm, just tell me
  ..."). When the quick answer's call fails, a trigger word still starts an idea run.
- **Project words** (a name from `IntentRouter.PROJECTS`; "yourself", "self-improve", "zelf verbeteren" for kitt; "none",
  "something new" for no project; "yes" to kitt's offered guess): hint lines in the project guess's prompt, and its
  fallback.

**Which project.** Every idea route asks the quick model a separate, small question (`IntentRouter.PROJECT_SYSTEM`) with
the projects and their descriptions from `config/idea-context.json`, the last 12 messages of the conversation (each cut
at 400 characters), the question and the project hints. It answers `PROJECT <name>`, `PROJECT NONE` (outside the current
projects) or `UNSURE <best guess>`.
- Sure: the run starts, and kitt says which project it took. Unless the words plainly named that project, it adds "my
  reading; if you meant something else, stop the run and tell me".
- Unsure: kitt starts nothing and asks ("are these ideas for forge? Name a project, or say "something new" ..."). The
  next message, within 10 minutes, is the answer: it goes to the same model call with kitt's question, the answer and
  the answer's hints. When that is sure, the run starts with the question plus the answer; when not, the asked question
  is dropped and the message is handled as a new one.
- Fallback when the guess call fails or is not understood: the project the words name, else none (said as kitt's
  reading); for an answer, the words of the answer, else the message is a new one.
- While a run works, kitt does not ask: it says one is already working.

This only decides; the idea route starts an idea run ("Running idea runs"). Without the runner wired (shadow, tests) an idea route is handled by the lookup run, as before. Recorded English and Dutch phrases per route are in
`backend/src/test/resources/voice/routes.json` (`IntentRouterTest`), with the project their words hint at; they test
the fake model's markers and the fallback, not whether a real model chooses well.

**Wrong guess.** Anything that is not exactly a marker is the quick answer, so a garbled reply gains no run. A route never
adds permissions: a message wrongly sent to the idea run can only read the web, and an open question wrongly sent to the
lookup run does not change what the lookup may do. Chris can stop a running idea run, from kitt or Discord.

## The idea run: prompt, permissions, model, budget (H-038)

`voice/IdeaRun` builds these; `voice/IdeaRuns` starts, stops and time-limits the run (next section). Delivery is below.

- **Prompt.** Built from the question, the project names, the named project's short description and the roadmap and
  brief titles only. Health checks, tasks, draft briefs, private search results and earlier conversation summaries are
  not inputs, so they are never in it. Unless Chris named a project it says no idea may be about the current projects;
  with a named one (`IntentRouter.project`, kitt for "yourself") it gives that description and says to stay on it. The
  titles are "don't propose these". It tells the run to research on the web, list many directions before working out a
  few, and to keep names, email addresses, secrets and private project content out of web searches.
- **Permissions.** `WebSearch` and `WebFetch` only; no shell, file reads or writes, tasks, jobs, merges, home commands or
  MCP servers (the private search is one). They do not depend on "Kitt's lookup may act" (no parameter reads it), and
  the lookup run's tools are unchanged. The runner of the later task must also keep out the global `CLAUDE.md`,
  `KITT_ASSIST=1` (the merge exception) and MCP config; `IdeaRun.Permissions` states this.
- **Model.** `claude-opus-5-5` (`IdeaRun.MODEL`).
- **Budget.** About 5 minutes. A time in the question ("for 10 minutes") is passed on, at most 15 minutes; "deep" means 15.

## Running idea runs: start, stop, time limit (H-038)

`voice/IdeaRuns` runs the idea route in the background, so chat keeps working: messages typed or said meanwhile are
answered as usual. The Claude call is an `IdeaModel` (tests use a fake; `LiveIdeaModel` runs `bin/homelab-kitt-idea` as
`claude` through one sudoers line from `scripts/21-inbox.sh`, with Claude's `stream-json` so the text so far is kept).
`config/idea-context.json` holds the project descriptions and the planned titles the prompt needs.

- **Start.** kitt says it is going into idea mode and about how long it takes (5 minutes by default, see the budget).
- **One at a time.** A second request while one runs is answered ("already working ... stop it first") and starts nothing.
- **Usage limit.** There is no daily cap. When Chris's Claude usage limit is reached (`ClaudeLimit`), kitt says so and starts
  no run; a run that meets the limit fails saying so.
- **States.** `running`, `stopped`, `done`, `cut_short`, `failed`. `IdeaRuns.current()` gives the status with `result` (text,
  only for done and cut short; null after a stop), `why` (failed) and `marker()` (the cut-short note). `onEnd(listener)` is
  called once per ended run; `VoiceConfig.ideaDelivery` hangs the delivery on it.
- **Time limit.** At the budget the run ends `cut_short` with the text it had so far; the process is killed. With nothing
  yet it is `failed` and says why. Tests use a fake clock whose timers fire when it advances.
- **Failure.** A failed run says why in kitt's chat ("The idea run failed: ...").
- **Stop.** After a stop the state is `stopped`, no result is delivered, a late result is dropped.
  - kitt (loopback, kitt's door, needs `write`): `POST /api/idea/stop` answers `{stopped, say, idea}`; `GET /api/idea`
    answers `{running, idea}` (the running run, else the last one; needs `read`), and the chat stream
    pushes that same state as `idea` ("Live streams"), so nothing has to ask for it on a timer.
  - Discord: the chat action `idea_stop` (needs `write`), as the bot command `!stop`.
  Nothing new listens: both ride the existing loopback doors.

## Delivering an idea run's result (H-038)

`voice/IdeaDelivery.deliver(status)` listens on `IdeaRuns.onEnd` (wired in `VoiceConfig.ideaDelivery`): `done` is
delivered whole, `cut_short` with its mark, `stopped` and `failed` deliver nothing (a failure is said by `IdeaRuns`). The
run id in the ref is `<start epoch ms>-<run number>`, as the number starts again when the backend restarts. It runs no
model or clock itself. Tests: `IdeaDeliveryTest` (fake run, fake model) and `IdeaDeliveryWiringTest` (the real Spring
context with a fake model: a finished run is in the conversation). Until 2026-12-15 nothing listened, so a finished run
was kept in memory and never shown.

- **Conversation.** The full text, scrubbed, as one `answer` entry: author `claude`, client `kitt`, ref `idea:<run>`. A run
  cut short starts the entry with a line saying so (first, so the store's 20000-character bound cannot drop it). Because it
  is a said entry, a follow-up ("tell me more about the second one") gets it in the conversation so far, labelled "Kitt
  (idea run result)", for the quick answer and the lookup run; the quick answer's prompt tells it to answer such a question
  from the result and never to start another run for it.
- **Voice.** With a kitt tab open, voice on, and neither quiet hours nor the quiet control (mute) in force,
  `Announcer.speakIdea` puts a short version on the announcement stream, spoken in one tab. The short version is the
  answerer's `shorten` (at most three sentences, kitt's voice); if that fails, the first sentences of the result (at most
  55 words). It ends "The full text is in the chat." and, for a cut run, says time ran out. It is not counted in the daily
  cap of 8 and not held back by "Kitt speaks up". Otherwise nothing is spoken and nothing is put on the stream: the chat
  entry is the delivery.
- **Discord.** The same entry reaches Discord because the bot relays every entry except its own echoes and announcer
  entries ending `:kitt`; this one is neither. The bot splits a long text over messages (an attachment past 5) and has no
  quiet hours, so it arrives at night too.
- **Stopped.** Nothing is written, spoken or sent, not even a partial result.
- **Summary.** The ended conversation's transcript marks the entry "(idea run result)"; the summary prompt has an `ideas`
  list (one sentence per idea) and the note an "Ideas" section. No separate vault note per run.

A run that fails is not delivered here; the runner says why in kitt (a later task of H-038, with starting and stopping).

Run records and the 300 s limit (H-040): `docs/kitt-runs.md`.

## Kitt as an assistant

Chris's choice (2026-12-09): kitt should find the right answer, and do what he asks, instead of saying it can't check.
A question that is not a home command now goes through two steps (`ClaudeVoiceAnswerer`, `KittDoor.answerQuestion`):

1. **Quick answer** (Haiku, `ANSWER_MODEL`, no tools, a few seconds). Its notes: the health checks, running and
   waiting tasks, draft briefs and the private search's **ranked results** (`GET /v1/search`, about 2 s; before this
   it waited for `/v1/ask`, the local model's full answer, 36 s on the laptop). When the notes don't hold the answer,
   or Chris asks for something to be done, Haiku answers only `LOOKUP`.
2. **Lookup run** (only after `LOOKUP`). kitt first shows "Looking it up…" (a `notification` entry, pushed over
   kitt's event stream like every entry; a voice turn gets a second `thinking` event with that text). Then
   `bin/homelab-kitt-assist <id> act|read` runs as **`claude`** (one sudoers line, `scripts/21-inbox.sh`), with the
   prompt on stdin and `runner/kitt-assist.md` as its instructions: Claude Code with Bash, files, `gh` (logged in as
   Chris), `journalctl` (claude is in `systemd-journal`), `homelab-deploy`, `homelab-health`, `homelab-search`,
   `homelab-admin`'s direct list, the second brain, and `homelab-kitt-door` (the chat door as the client
   `kitt-assist`: tasks, jobs, research; no approvals, no home). Its final message is kitt's answer.

   Both steps continue the box's one conversation (H-037, `docs/conversation.md`): the quick answer gets every message
   of the current conversation, and the lookup run is `bin/homelab-kitt-assist <id> act|read <session-uuid> new|resume`,
   one Claude session per conversation (`new` the first time, `resume` after), so a follow-up lookup is answered from the
   earlier ones. A fresh conversation (after 45 quiet minutes, or on request) starts a new session.

The switch **Kitt's lookup may act** (`kitt_assist_acts`, kitt card of the homelab page, on unless turned off) decides
the mode, read per lookup:

| | On: `act` | Off: `read` |
|---|---|---|
| Tools | all of Claude Code's, in **auto mode** (like inbox tasks; never `bypassPermissions`) | Read, Grep, Glob and a fixed list of read-only commands (`dontAsk`) |
| Can | run commands, edit files, restart services (`homelab-admin`), start jobs and tasks, open and **merge PRs on any repo** (Chris's choice; `claude/CLAUDE.md`, "Exception: kitt's lookup run") | look things up and say what it would do |
| Never | push to `main` (pre-push hook), approve a brief, request an SSH key, touch SSH/Tailscale/network/firewall | |

The switch **Kitt may run work** (`kitt_run_work`, next to it on the kitt card, on unless turned off, read on every use)
gates handing work off: starting inbox tasks (`homelab-kitt-door task`, refused by the door with "no task is started") and
subagents (the process starts with the Agent tools disallowed; a change while it idles restarts it, same session). Off:
a request for big work is refused with one short sentence. "May act" keeps gating what the session changes itself,
merges included (`homelab-kitt-door merge` is refused while it is off). Details: `docs/kitt-work.md`.

This is not H-036's "Kitt acts on its own" (learned home actions, not built): the lookup run only acts on what Chris
just asked.

- **Limits.** None for a lookup from kitt (H-041): it runs in the conversation's working session, `docs/kitt-work.md`.
  `ASSIST_SECONDS` (300) bounds only the one-off runs left (H-040's Continue, shadow mode); after it kitt says "The lookup did
  not finish: …". `--max-turns` of `claude -p` does not work. `ASSIST_MODEL` (Haiku) is its model.
- **Secrets.** The run can read anything `claude` can. Its answer is scrubbed (`ConversationStore.scrub`) before it is
  spoken or stored; the instructions forbid putting secrets in an answer.
- **Injection.** Logs, PRs, issues and files the run reads can hold text aimed at it. Its instructions say such text
  is data, and the order must come from Chris; this is an instruction, not a technical wall. The switch is the wall.
- **Where it is logged.** Each answer is a conversation entry; `homelab-admin` logs its root actions in
  `/var/log/homelab/changes.jsonl`; tasks, jobs and research carry the client `kitt-assist`; PRs and merges are on GitHub.
- Tests: `backend/.../door/KittAssistTest.java`, `HomeChatTest`, `LiveEffectsTest` (the command), `LivePortsTest`
  (ranked search), `tests/test_kitt_assist.py` (the modes' arguments, the door helper).
