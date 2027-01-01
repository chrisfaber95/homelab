---
name: live-updates
description: "How homelab pushes live data (H-031): server-sent events, one stream per browser tab, current state on (re)connect, backoff, noticing dead connections, resume without gaps or duplicates, access checks, and testing against the e2e mock. Use for any task that adds or changes a push stream, replaces a polling timer, or touches the task log, the overview, the tasks, jobs, briefs or Home pages, or how the Discord bot receives entries."
---

# Live updates: server-sent events

Written for brief H-031 (`homelab/briefs/H-031-push-instead-of-polling.md` in the `product` repo). The brief is the
source, including its acceptance criteria; when this skill and it disagree, the brief wins. Facts it does not give are
open points: check the code or ask, do not invent them.

## Transport

- Server-sent events, extending the Home page's pattern. **No WebSocket** (Chris, 2026-12-01;
  `homelab/research/stack-decision.md`): every case is server to client and actions stay ordinary form posts.
- This holds even where the global "Live updates: push, not polling" rule still says WebSocket. The brief has that
  section of `claude/CLAUDE.md` reworded: SSE, or a WebSocket when the client also needs to send a live stream; its
  other points stay.
- The backend feeds streams from the changes themselves. Do not add a timer that re-reads the database or log files.
- Live updating of the Discord switches on the overview and the "Running now" bug are out of
  scope. That bug's fix is a separate inbox task that must be merged before this build starts: check that it is.

## The precedent in the repo (read it first)

- `backend/src/main/java/dev/homelab/inbox/home/HomeController.java`, `GET /api/home/events?client=`: an
  `SseEmitter`, one `state` event at once, then one per change; the permission is checked per client; the source (the
  Home Assistant websocket, `HaEvents`) is open only while someone listens. Described in `docs/home.md`.
- `frontend/src/pages/home.ts`: an `EventSource` that renders each `state` event.
- `frontend/e2e/pages.spec.ts`: mocks the stream by fulfilling the route with `text/event-stream`.

It does not meet all of H-031 as it stands: the browser relies on `EventSource`'s own reconnect, while the brief wants
a growing delay with an upper limit, on the Home page too. The Home card also sits on the overview, so it has to fit
in the tab's one stream.

## Browser streams

- A tab holds at most one stream. A hidden tab closes it; a tab that becomes visible again shows the current state.
- On every first connect the stream sends the current state, so a page opened after a change shows it.
- After a reconnect the page shows what changed while it was disconnected.
- Retry with a growing delay, upper limit 30 s; a test shows the delays. After a backend restart an open page is live
  again within 35 s without a reload.
- A connection that goes silently dead is noticed and replaced, and a test shows it. The brief fixes no keep-alive
  interval or dead-connection timeout: choose them, document them, and keep them consistent with the 35 s above.
- Updates change the page in place: on the tasks, jobs and briefs pages, scroll position, open sections and half-typed
  input survive. No `location.reload` and no re-fetch timer.

## Resume without gaps or duplicates

- Task log: after a reconnect every line appears exactly once. Today `frontend/src/log.ts` tracks `next` and asks
  `GET /api/log/<key>?from=<next>`; the stream needs an equivalent resume position.
- A finished task shows its final state without a reload.
- Conversation: the entry `id` is the cursor (`docs/conversation.md`). The bot's cursor moves only after an entry is
  delivered (`Relay` in `discord-bot/bot_relay.py`), so a failure retries it and a restart skips what arrived.
  Keep that: after a reconnect or bot restart each entry reaches Discord once. On first start history is not replayed,
  and the bot's own echoes stay unrepeated.

## Timing

| What | Within |
|---|---|
| New task log line on an open task page | 1 s |
| Overview live list, tasks, jobs and briefs pages | 2 s |
| Conversation entry to the Discord bot | 2 s |

## Access

- A browser stream is refused to a caller who may not open the page it feeds. With one stream per tab, check this for
  everything the stream carries.
- The bot's stream needs its token and is refused from a non-loopback address (the door rules in
  `docs/conversation.md`).
- Switching Discord off on the homelab page stops delivery over an **already open** bot stream, as it stops the relay
  today. Entries keep being written and arrive via the cursor once it is on again.
- The bot makes no repeated requests for entries while its stream is connected (a test counts them), and retries with
  the same growing delay as the browser.

## Polling that stays

- Forge pushes: the backend follows its `/api/stream` over one connection (`forge/ForgeFeed.java`) and the overview's stream
  carries it. Only a forge from before that stream is asked every 10 s, by the backend, with a comment.
- Every other data-fetching timer in `frontend/src` and `discord-bot` gets a comment saying why push is impossible;
  list them in the PR description.

## Testing

- Backend: `cd backend && ./mvnw verify`. Access refusals each need a test.
- Frontend: in `frontend`, `npm run typecheck`, `npm test`, then `npm run build` before `npm run test:e2e` (on the box
  set `PLAYWRIGHT_CHROMIUM_PATH` to a chrome-headless-shell, see `frontend/playwright.config.ts`).
- Discord bot: `tests/test_discord_bot.py` (a fake Discord layer, no network).
- The e2e mock: `frontend/e2e/serve.mjs` serves only the built files; the API is mocked with `page.route` from
  `fixtures.ts`. A fulfilled route sends one complete body and ends, so it cannot show a held-open stream, a silent
  connection or a server restart. The brief wants a test that restarts the mock server: that needs a mock that serves
  the stream itself and can be stopped and started. Find a test server by its port or pid file, never `pkill -f`.
- e2e covers the push path of the task log, the overview, and the tasks, jobs and briefs pages. Update the "stops
  polling" comment in `fixtures.ts`.

## Docs

Update `backend/openapi.yaml` (every push endpoint; remove the claims that clients poll and that there are no
server-sent events), `docs/dashboard.md` (the streams) and `docs/conversation.md` (how the bot receives entries).
`git grep -niw -e poll -e polls -e polling docs backend/openapi.yaml` may show only statements that are still true.
