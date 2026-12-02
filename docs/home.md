# Home service (H-019)

The home module of the inbox backend (`backend/src/main/java/dev/homelab/inbox/home/`) is the only place that talks to
Home Assistant (H-008) for the home feature. The homelab page, kitt and the conversation (kitt chat, Discord) all go
through it. It adds **no listening port**: the API is served by the existing backend, behind the same front door as every
other route. Home Assistant itself gets no new way in; the backend only calls it on its tailnet address (`HOME_URL`).

## The Home Assistant token

The module has its **own** long-lived token, separate from the f1-dashboard's (`/etc/homelab/ha-token`).

1. Open Home Assistant (`http://homelab:8110`) and click your user (bottom left) > **Security**.
2. Under **Long-lived access tokens** choose **Create token**, name it `homelab-home` and copy it (it is shown once).
3. On the box, as root, write it without echoing it, owned by the backend's account (`inbox-runner`), mode 600:

   ```
   install -m 600 -o inbox-runner -g inbox-runner /dev/null /etc/homelab/home-token
   read -rs T && printf '%s' "$T" > /etc/homelab/home-token; unset T
   ```
4. No restart is needed: the file is read on every call. `HOME_TOKEN_FILE` (env) moves it; `HOME_URL` in
   `config/inbox.conf` is Home Assistant's address.

The token stays in that file. It goes only into the `Authorization` header of the call to Home Assistant; it is never
logged, returned to a client, put in the repo or the conversation. To rotate it, delete the token in Home Assistant,
create a new one and overwrite the file. A missing or refused token shows as "unreachable".

## The picked list

Chris picks what the clients may use. The box keeps the list (`/var/lib/homelab-inbox/home/picked.json`), not kitt: a
wiped kitt shows the same items. Per item two ticks: **shown** (it appears in clients and can be acted on) and **on the
card** (it also appears on the homelab page's card; it implies shown).

- Kinds: `light`, `switch`, `scene`, `automation`, `sensor`. Locks, alarm panels, garage doors, covers and cameras are
  never listed and cannot be ticked.
- Edit mode = `GET /api/home/items`: everything Home Assistant knows of those kinds, by area, with the ticks, and
  `clients` (per client its runtime `switch` and effective `home_control`, for the switches on the homelab page).
  A ticked item that Home Assistant no longer knows is listed under `missing` there and **nowhere else** (not in the
  state, not on the card). Its tick stays, so it returns when Home Assistant knows it again.
- Tick or untick with `POST /api/home/pick` `{client, item, shown, card}`.

## Allowed actions

`POST /api/home/action` `{client, item, action, value | rgb}`; only on ticked items, and nothing else exists:

| Kind | Actions |
|---|---|
| light, switch | `on`, `off` |
| light | `brightness` (`value` 0 to 100), `colour` (`rgb` `[r,g,b]`, 0 to 255), only if the light supports them |
| scene | `start` |
| automation | `on`, `off`, `run` (run now) |
| sensor | read only |

Anything else, and any action on an unticked item, is refused (HTTP 403, `{"refused": true, "error": ...}`).
No confirm is asked (Chris's choice of 2026-11-13); the per-client switch is the brake.

## State and live changes

- `GET /api/home/state?client=<name>`: `reachable`, `lights_on` (picked lights that are on), `unavailable` (picked
  devices), `items` (per item its state, area, `card` tick; lights also `supports_brightness`, `supports_colour`,
  `brightness`, `rgb`; sensors `unit`) and `home_control` for that client.
- `GET /api/home/events?client=<name>`: the same as server-sent events (`event: state`): one at once, then one on every
  change. Nothing polls: while at least one client listens, the backend holds one websocket to Home Assistant
  (`/api/websocket`, authenticated with the home token, subscribed to `state_changed`). When a ticked item changes it
  re-reads the states (events for other items are ignored; bursts are merged within 100 ms) and pushes the result, so a
  change made in Home Assistant's page, the phone app or the f1-dashboard reaches clients in well under a second and
  clients need no polling or reload. After an action from a client the state is pushed at once. After every
  (re)connect the state is re-read, so nothing is lost; if the websocket drops, clients are told (`reachable: false` when
  Home Assistant is down) and the backend reconnects with a pause of 2 s growing to 30 s. When the last client leaves, the
  websocket is closed.
- The overview stream `GET /api/stream/overview` (`docs/dashboard.md`, "Push streams") carries the same state as its
  own `home` event for client `homelab`: one at once on connect and one on every push above (a change Home Assistant
  reports, an action, a switch). An open overview stream counts as a listener, so it keeps the websocket open and the
  last one to close stops it. When the home control of `homelab` is off the event still comes, with `home_control: false`
  and its message, as `GET /api/home/state` gives; an unknown client gets the error body. The `state` event of that
  stream stays the live list. No timer is involved: `HomeController` implements `HomeFeed`, which `PushStreams` listens to.
- Home Assistant down: `reachable: false`, no items, and the rest of the backend works as before.

## Clients and home control

Every request names its client: `kitt`, `homelab` (the homelab page) or `discord`. Each has `"home": true|false` in
`config/clients.json`, read on every request, so editing it takes effect without a restart. A second, runtime switch per
client (`POST /api/home/switch` `{client, on}`, stored in `switches.json`; the switch on the homelab page uses it)
turns the control off without touching the file. Home control is on only when both are on.

With home control off the client still gets the state (`home_control: false`), and its actions are refused with
`home control is off`. The check is on the box on every request, never trusted from the client. The client name is
what the caller says: who may reach the backend at all is the front door's job (tailnet owner check, CSRF) and, for
kitt, its door.

To switch home control off for a client (see "The home card and edit mode"): set `"home": false` on it in `config/clients.json` (PR), or use the switch on
the homelab page, or `POST /api/home/switch`.

## Log

Every action, refused ones included, is one line in `/var/lib/homelab-inbox/home/actions.jsonl` with `time`, `client`,
`item`, `action` and `result` (`ok`, `refused: ...`, `failed: ...`), and in the backend's journal. Never the token.

## The home card and edit mode (homelab page)

The Overview of the homelab page has a **Home** card (`frontend/src/pages/home.ts`). It works on its own: it needs
only this service, not kitt and not Discord (neither has to be built or running). Its requests name the client
`homelab`.

- The card says whether Home Assistant is reachable, how many lights are on, and lists the items ticked **on the card**
  with their toggle (lights, switches, automations) or **Start** button (scenes); sensors show their value. It links to
  Home Assistant's own page (the `Home Assistant` line of `config/services.conf`). It follows the `home` events of the overview's
  one stream (`GET /api/stream/overview`, through the shared client `frontend/src/stream.ts`: no stream of its own, retry
  with a growing delay), so a change made anywhere shows without a reload.
- **How to pick items:** press **Edit** on the card. It lists everything Home Assistant knows of the kinds light, switch,
  scene, automation and sensor, grouped by area. Each item has two ticks: **shown** (it appears in clients and can be
  acted on) and **on the card** (it also appears on this card; ticking it ticks shown). Every tick is saved on the box at
  once (`POST /api/home/pick`), so kitt shows the same list. Press **Done** to close. A ticked item that Home Assistant no
  longer knows is listed under **Missing** in edit mode only, with its ticks kept; nowhere else.
- **How to switch home control off per client:** under **Home control per client** on the card there is one switch each
  for kitt, the homelab page and Discord. They take effect at once, without a restart (`POST /api/home/switch`). With
  home control off, a client still shows the state, but its controls are disabled and say home control is off; its
  actions are refused and logged. A client shows "off in config/clients.json" when `"home": false` is set there, which a
  switch cannot override.

## Not here

kitt's Home screen, the chat interpretation by the local model and kitt's deployment wiring are other tasks of H-019;
they use this API.
