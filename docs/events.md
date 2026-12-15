# Box events (H-035)

What kitt has to talk about, as events on the backend's change bus. This is the source side only: the announcer
(grouping, caps, quiet hours, Discord routing) is built on top of it by other tasks of H-035.

Code: `backend/src/main/java/dev/homelab/inbox/events/`. Test: `BoxEventsTest`.

## How an event travels

1. A source calls `BoxEvents.emit(event)`. It stores the event in the `kv` table under `event:<id>` (insert, so an id is
   stored once, across restarts and threads) and then publishes `ChangeBus.Kind.EVENT` with the event id as key.
   A second emit with the same id stores and publishes nothing.
2. A consumer listens on the bus, gets the id and reads the event with `BoxEvents.find(id)`. After a restart or a missed
   signal it catches up with `BoxEvents.recent(n)` and de-duplicates on `id`.
3. Events are kept for 14 days.

## Kinds and payloads

Every event has `id` (stable and unique: the same happening always gets the same id), `kind`, `at` (UTC, ISO seconds),
`test` (true only for the fake feed) and a `payload`.

| Kind | Source | Id | Payload |
|---|---|---|---|
| `task_done` | task row ended in `pr_open`, `merged` or `answered`; a build (repo `brief`) when its handoff is set. Change bus `TASK` | `task:<id>:done` | `task`, `repo`, `build` (true for a build), `status`, `title`, optional `brief`, `summary`, `note`, `pr_url` |
| `task_failed` | task or build row ended in `failed`, `capped` or `refused`. Change bus `TASK` | `task:<id>:failed` | as `task_done` |
| `pr_opened` | a task kitt started opened a PR (`work_links`, `results.ResultFollowups`). Change bus `TASK` | `pr-opened:<owner/repo>#<number>` | `repo`, `number`, `title`, `url`, `task`, `conversation` |
| `ci_green` / `ci_red` | CI finished on a PR kitt or its task opened, repo in `config/repos.conf`; polled every 30 s (`results.watch-seconds`) | `ci:<owner/repo>#<number>:<head sha>` | `repo`, `number`, `title`, `url`, `sha`, `conversation`, optional `task` |
| `job_failed` | a scheduled (not manual) job run ended `failed`. Change bus `RUN` | `run:<run id>:failed` | `run`, `job`, optional `note` |
| `brief_waiting` | a brief with status `draft` on main of the product repo ("To approve" on the Briefs tab) | `brief:<brief id>:waiting` | `brief`, `title` |
| `pr_merged` | a merged PR of any repo in `config/repos.conf` (GitHub, read-only, `GET /repos/<slug>/pulls?state=closed`) | `pr:<owner/repo>#<number>` | `repo`, `number`, `title`, `url`, `author`; `at` is the merge time |
| `deploy_ok` | `last_deploy.ok` true in `/srv/homelab/state/<repo>.json` (written by `homelab-deploy`) | `deploy:<repo>:<sha>:<last_deploy.at>` | `repo`, `slug`, `sha`, `message`, `subject` |
| `deploy_failed` | `last_deploy.ok` false there | same | `repo`, `slug`, `sha`, `message`, optional `previous_sha` |
| `health_red` | the health check turned red: a check in `/var/lib/homelab/monitor/checks.json` is `notified` (failed two rounds, `docs/monitor.md`) | `health:red:<monitor round time>` | `checks`: name to text of each failing check |
| `health_green` | no check is notified any more | `health:green:<monitor round time>` | none |

Notes:

- Task and job events are derived from the signals that already exist (`TASK`, `RUN`); they reach the bus the moment the
  row is written. A row that ended more than 15 minutes before the signal (an old task being touched) is history and
  gives no event.
- Deploys, health, merged PRs and draft briefs have no signal, so `EventWatcher` reads them every 30 s
  (`events.watch-seconds`), only with `core.effects=live`. An event reaches the bus within about 30 s of the box's own
  state changing. Health goes red after the monitor's two rounds (about 4 minutes), because the monitor itself waits that
  long before it calls a check red; the event follows the monitor's decision.
- Health events fire only on a change of the overall state (green to red, red to green), never on every pass. A second
  check failing while the box is already red gives no new event.
- The first time a source is seen (first pass after install, or a repo newly added to `repos.conf`) what is already there
  is stored without being published, so installing this does not announce the past. A merge older than 30 minutes is
  stored silently too.
- PR merged covers every repo in `repos.conf`, once per distinct `owner/repo` (homelab is listed twice and is read once).
  The inbox's own follow-up of its tasks' PRs is separate and unchanged.
- Forge: its repos are not in `repos.conf`, and the box sees nothing of forge's progress beyond forge's own deploy
  (`state/forge.json`, a `deploy_ok` or `deploy_failed` like any service). So there is no forge event; the briefing reads
  forge's own status page (`forgePageUrl`) instead.

## The fake feed

`POST /internal/events/fake` (loopback, facade secret like every `/internal` route) injects any kind. With the front door on (since the cut-over) the front door refuses loopback calls, so this one route has its own door, `FakeEventDoorFilter`: loopback peer address, `POST`, and the facade secret from `/var/lib/homelab-inbox/backend-secret`; every other `/internal` path stays behind the front door:

```
curl -s -H "X-Inbox-Facade: $(cat /var/lib/homelab-inbox/backend-secret)" -H 'Content-Type: application/json' \
  -d '{"kind":"deploy_failed"}' http://127.0.0.1:8105/internal/events/fake
```

Body: `kind` (one of the wire names above, required), `id` (optional; fixed ids test de-duplication: the second call gives
409), `payload` (optional; default is a sample of that kind's shape). The event goes through the same `emit` as a real
one, so it reaches the bus the same way, but it has `test: true` and its id starts with `test:`. Consumers must not count a
test event towards the daily cap or send it to Discord. `GET /internal/events?limit=50` lists the newest events, test
events included, which is how a post-deploy check can see its event arrive. In Java use `FakeEventFeed.inject`.

The post-deploy check (`bin/homelab-voice-check`, `docs/voice.md`) uses the feed: it injects a `deploy_ok` test event whose payload has
`"flush": true`. The announcer delivers such a test event at once (real events keep waiting for their window), so the event is on
kitt's announcement stream within a second.
