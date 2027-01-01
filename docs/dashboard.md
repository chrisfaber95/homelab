# Homelab-pagina (F-024)

Eén pagina voor alles: **`http://homelab.tail4eb878.ts.net:8105`** (Tailscale aan). Het overzicht bovenaan zegt in één
zin of alles in orde is, wat er nu draait en welke job hierna komt. De tabs **Taken** (F-021), **Jobs** (F-022),
**Geheugen** (F-023), **Search** (H-012, `docs/search.md`: vragen met bronvermelding), **Skills** en **SSH** (een SSH-sleutel aanvragen, `docs/admin.md`) zitten op dezelfde pagina. Het oude overzicht op poort 8104 verwijst hierheen.

## Op het overzicht

- **De statuszin**: "Alles in orde.", of welke check faalt of aandacht vraagt, of dat de bewaking al meer dan 10
  minuten niet gecontroleerd heeft. Het lampje erboven en de scanner eronder zijn groen/blauw, oker of rood.
- **Nu bezig**: elke inbox-taak en job die nu draait, met het model (Claude en welk model, of het lokale model) en hoe
  lang hij al loopt. **Log tonen** laat het log meelopen (hooguit ~2 s achter): wat Claude zegt, welke tools hij
  gebruikt en wat die teruggeven (alleen de eerste regel). Iets wat op een token of wachtwoord lijkt, staat er als
  `[verborgen]`. **Annuleren** werkt als in F-021; een lokale job-run stopt meteen. Een afgeronde run verdwijnt binnen
  een paar seconden. Ook op de pagina van een taak of run staat zijn log.
- **Jobs**: per job een baan met de runs van de laatste 7 dagen (links, 70% van de breedte) en de geplande runs van de
  komende 24 uur (rechts, 30%), met een lijn op "nu". Dicht rondje: gelukt (groen) of PR (blauw); ruit: mislukt;
  oker: wacht op de daglimiet of stelt een vraag; open rondje: bezig of gepland. Elk merkje linkt naar zijn run;
  "Nu draaien" staat op de pagina van de job en gaat door dezelfde rij, regels en daglimiet als een geplande run.
- **Wijzigingen op de box**: de laatste vijf via `homelab-admin` (F-019).
- **Deze week** (de laatste 7 dagen, per dag als staafjes, vandaag in blauw):
  - lokaal model: calls uit het F-017-log (alle callers);
  - Claude voor jobs: runs tegen de daglimiet `JOB_CLAUDE_CAP` (de stippellijn);
  - Claude voor jouw taken: inbox-taken die je stuurde;
  - tijd bespaard: de `minutes` uit het job-bestand, voor elke gelukte run (ok of PR), per soort job. Een job zonder
    `minutes` telt niet mee. De waarde wordt bij het starten van een run vastgelegd.
  Het echte verbruik van je Claude-abonnement kan de box niet lezen; de pagina telt alleen de runs van de box zelf.
- **Kitt voice** (H-033): a **Voice** switch for kitt (off hides kitt's mic button), an **Approve by voice** switch (off by
  default) and a voice picker: the English voices of the voice service, each with a **Play sample** button; picking one is
  kitt's voice from the next voice turn. Nothing needs a restart. Details in `docs/voice.md`.
- **Kitt conversations** (H-037): the idle period (minutes of quiet after which the next message starts a fresh
  conversation, default 45, saved with `POST /kitt/idle`, no restart) and the summaries kitt saved of ended conversations:
  date, first line and whether the vault processed the note (`docs/conversation.md`, "Summaries of ended conversations").
- **Services**: the address of every service on the box (from `config/services.conf`: `name | address | what it is`;
  http(s) addresses are links, SSH commands are shown as code) and how to start the designer (`docs/briefs.md`).
- **Gezondheid** (alleen lezen, uit F-020): de checks die niet in orde zijn, alle checks onder "Alle checks", de
  deploys en de laatste backup.

## Toegang

Zoals in F-021: alleen apparaten van jouw Tailscale-login, niet het LAN, niet het internet. De pagina laadt alleen
eigen bestanden (stijl, script en lettertypen komen van de box zelf) en toont geen geheimen. Zonder JavaScript werkt
alles behalve het meelopende log en de live lijst (die tonen dan de stand bij het laden).

## Vormgeving

Futuristisch, donker en blauw, naar de KITT-skin ("Co-pilot") van de claude-dashboard (keuze van de gebruiker,
2026-10-26): bijna zwart met een blauwe gloed, doorschijnende panelen, kleine labels in JetBrains Mono en de rest in
Space Grotesk (beide OFL, in `frontend/src/styles/fonts`, dezelfde bestanden als de claude-dashboard). Blauw is het accent; rood
betekent alleen "faalt". Onder de statuszin loopt een **scanner** (LED-segmenten met een heen en weer lopend licht):
langzaam als het rustig is, snel zolang er iets draait, oker of rood als er iets aandacht vraagt of faalt.
De staafjes van Deze week zijn LED-staafjes. Alleen donker, zoals de KITT-skin (de brief vroeg licht en donker; de
gebruiker koos voor alleen donker). Animaties lopen altijd, zoals in de claude-dashboard, en raken alleen transform,
opacity en background-position. Op de telefoon staan de panelen onder elkaar: nu bezig, jobs, deze week, gezondheid,
wijzigingen. Stijl: `frontend/src/styles/` (SCSS); de pagina's zijn TypeScript (`frontend/`); `web/`, `web/app.js` en `pages.py` bestaan niet meer.

## Frontend project (H-021)

`frontend/` is the TypeScript frontend: Vite and plain TypeScript, no UI framework, all dependencies pinned in
`package.json` and `package-lock.json`. Its types come from `backend/openapi.yaml` (`src/api/schema.d.ts`, generated).
Every page is ported (H-022): `src/pages/` has one file per page (overview, jobs, job, tasks, task, briefs, memory, skills, search, ssh), each reading its JSON endpoint from `backend/openapi.yaml`.
`src/main.ts` picks the page by path, `src/shell.ts` draws the header with the tabs, `src/format.ts` has the Dutch time
texts (tests in `format.test.ts`). The stylesheet is SCSS in `frontend/src/styles/` (`app.scss` pulls in one partial per part of the page, in cascade order; the breakpoints are variables in `_breakpoints.scss`), the fonts are in `frontend/src/styles/fonts/`. `main.ts` imports it, so the Vite build emits a hashed CSS file and fonts under `/app/assets/`. The backend holds no styling and has no `/static/` route; the pages it renders itself (404, a refused form, "De frontend is niet gebouwd") carry a small inline `<style>` (`ErrorPage.STYLE`), tested in `ErrorPageTest`.
Vite builds with `base: "/app/"` (the inbox serves the build under `/app/`).

npm scripts (run in `frontend/`, install with `npm ci --ignore-scripts`):

- `npm run gen:types`: regenerate `src/api/schema.d.ts` from `../backend/openapi.yaml` (openapi-typescript).
- `npm run lint`: `oxlint` (`.oxlintrc.json`: wrong code, unused and unreachable code, import cycles), then
  `tsc --noEmit -p tsconfig.lint.json`. The page builds its elements with `el()` and has no JSX, so the accessibility
  rules are our own: `lint/a11y.js` (a field without a label, a button or link without text, an image without alt, a
  misspelt role or aria attribute). Their test, `lint/a11y.test.ts`, runs the real linter on `lint/fixtures/`.
- `npm run typecheck`: `tsc --noEmit`.
- `npm test`: `vitest run`.
- `npm run build`: `vite build`, output in `frontend/dist`.
- `npm run test:e2e`: Playwright presence checks (H-029), after `npm run build`. Loads every page tab and one task page
  and checks the main heading, the section navigation and the section headings are there, and that the stylesheet and
  font load without a 404, with the API mocked from `e2e/fixtures.ts` and the clock pinned. It asserts no position,
  styling or pixels, so a layout change does not break it. `e2e/serve.mjs` serves `dist/` under `/app/`. On the
  box set `PLAYWRIGHT_CHROMIUM_PATH` to a `chrome-headless-shell`; CI runs `npx playwright install --with-deps chromium`.

CI (`.github/workflows/ci.yml`, job `frontend`, on every pull request): `npm ci --ignore-scripts`, lint, typecheck,
tests, build, a check that `dist/index.html` exists, the Playwright presence tests, and a check that `npm run gen:types` leaves `src/api/schema.d.ts`
unchanged (the committed types match `backend/openapi.yaml`).

In short, how the frontend fits into the inbox (details in the sections below):

- `GET /api/session` returns the CSRF token; mutating `/api/*` requests send it as `X-CSRF-Token`; errors under `/api/*`
  are `{"error": "..."}`.
- `GET /api/jobs-page` returns what the Jobs page renders (counter, drafts, catalogue, jobs, latest runs) as JSON
  (`overview.jobs_data`). `/api/jobs` is kitt's door, hence the name. The Jobs page is TypeScript (`frontend/src/pages/jobs.ts`); its forms are the
  same HTML forms as before (hidden `csrf` field, same actions).
- `PORTED_PAGES` defaults to `/,/jobs,/job,/draft,/run,/research,/memory,/search,/skills,/ssh,/taken,/task,/briefs` (Overview, Jobs, Search (`frontend/src/pages/search.ts`, data from `/api/search/*`), Memory (`frontend/src/pages/memory.ts`, data from `GET /api/memory` and `GET /api/memory/e/<id>`; `/memory/e/<id>` is the Memory path for an entry that exists; the add, save and delete forms post to `/memory/add` and `/memory/e/<id>/save|delete` with fetch and show the `{error}` of a 400), Skills (`frontend/src/pages/skills.ts`, data from `GET /api/skills`), SSH, the Tasks pages and Briefs; `/task` stands for every `/task/<id>`, likewise `/job`, `/draft` and `/run` (for a job, draft or run that exists; see "Job pages") and `/research` (also at `/job/research`); the SSH page is `frontend/src/pages/ssh.ts`, data from `GET /api/ssh`, form posting to `POST /api/ssh`); every other page is still rendered by the Python inbox. A path listed there gets `frontend/dist/index.html`. Without a
  build, these pages (and `/briefs/<id>`) answer 503 ("The frontend build is missing"), because their Python versions are gone. Since H-028 X2 the Java inbox serves all of them (`core/UiController`); the Python server and its `PORTED_PAGES` switch no longer exist.
- The Briefs page (`frontend/src/pages/briefs.ts`) reads `GET /api/briefs` and `GET /api/briefs/<id>`. Approve & build, Build and
  Park POST to `/briefs/<id>/build|park` as before; the script follows the redirect, and a failure is a 400 `{"error"}` that is
  shown above the list.
- `scripts/21-inbox.sh` builds `frontend/dist` with `npm ci --ignore-scripts` as an unprivileged throwaway user (never as
  root), installs it to `/usr/local/lib/homelab/frontend/dist` and checks the result itself.

## Job pages (H-022 F7b)

`/job/<name>`, `/draft/<id>`, `/run/<id>` and `/research` are TypeScript (`job.ts`, `draft.ts`, `run.ts` and
`research.ts` in `frontend/src/pages/`, with what they share in `job-parts.ts`; the live log of a local run is `log.ts`). They update
in place from their push streams ("Push streams" below). Data: `GET /api/job/<name>` (facts, file and history; `facts` is null for a broken file),
`GET /api/draft/<id>`, `GET /api/run/<id>` (with `log_key`, `cancellable`) and `GET /api/research` (`overview.job_detail`,
`draft_detail`, `run_detail`, `research_data`). A page for an unknown name or id is a 404 page, with or without a build;
without a build the others answer 503. The forms post to the same URLs as before (`/job/<name>/run|pause|resume|save|change|delete`,
`/draft/<id>/confirm|cancel`, `/run/<id>/cancel`, `/research/ask`) with fetch (`frontend/src/form.ts`): a 303 is followed, and a
failure is a 400 (429 for the research cap) `{"error": "..."}` that the page shows above the form, so what you typed stays in the box.
A job named `research` makes `/job/research` that job and `/research` a 404. Tests: `tests/test_inbox_job_pages_api.py`.

## Tasks pages (H-022 F10)

`/taken` and `/task/<id>` are TypeScript (`frontend/src/pages/tasks.ts`, `task.ts`; the live log is `log.ts`). Forms are
plain HTML forms (hidden `csrf` field, POST, 303 redirect) as before. Nothing polls: the task list is updated in place from
`GET /api/stream/tasks` and the live log from `GET /api/stream/log/t<id>` ("Push streams" below). An unknown task id or a query string on `/task/<id>` is still a 404.

`GET /api/tasks` returns what `/taken` renders (repos for the form, `queue`, `history`) and `GET /api/tasks/<id>` what
`/task/<id>` renders: the task, its derived facts, `actions` (which forms apply) and `log` (the lines so far, `next`,
`done`). The live log's later lines and final state are pushed on `GET /api/stream/log/t<id>` ("Push streams" below). The builders are
`tasks_view` and `task_view` in `overview.py`; both carry the `timezone` the times are shown in. Contract: `backend/openapi.yaml`; tests:
`tests/test_inbox_tasks_api.py`.

## JSON API: CSRF token and errors (H-021)

The page's JavaScript talks to `/api/*` (contract: `backend/openapi.yaml`). Two rules apply to every `/api/*` call of
the page (the chat and kitt doors have their own checks):

- `GET /api/session` returns `{"csrf_token": "..."}`. Every mutating request (POST, PUT, PATCH, DELETE) must send it as
  the header `X-CSRF-Token`, next to the `Origin` of the page. A missing or wrong token is 403. `frontend/src/api/client.ts` fetches
  the token once (`csrfToken()`) before its POSTs. The HTML forms keep
  their hidden `csrf` field; `/api/*` does not accept the field.
- Every error under `/api/*` is `{"error": "text"}`: a refused caller (403), an unknown route (404), a bad parameter
  (400), a failure of an upstream (502) and an unexpected exception (500, details in the journal). The `{"error":
  {"message": ...}}` of forge and the search API is unwrapped by the inbox. PUT, PATCH and DELETE are not implemented
  and answer 405 after the token check.

Tests: `FrontDoorTest` and `CsrfTest` (Java), `tests/test_inbox_contract.py` (against a running Java inbox). Outside `/api/`, errors and refused forms answer with a small HTML page (`frontdoor/ErrorPage.java`).

## Beheer

Alles zit in de Java-dienst `homelab-inbox-backend` (sinds H-028; de Python-dienst `homelab-inbox` is verwijderd). Na een wijziging aan
`backend/`, `frontend/` of de config: `sudo bash /var/lib/homelab/repo/scripts/27-backend.sh` (bouwt en installeert de jar met de UI) en
voor de runners en accounts `scripts/21-inbox.sh`. Logs van taken en runs staan in `/var/lib/homelab-inbox/logs/` (één bestand per taak
of run). Testen zonder root: `cd backend && ./mvnw verify`; de gegevens van de pagina's staan in `backend/.../read/` en `core/`, de
toegangscontrole en het CSRF-token in `frontdoor/`; de pagina's zelf zijn TypeScript in `frontend/`. Voor de gezondheid: `MONITOR_DIR`,
`DEPLOY_STATE` en `BACKUP_STATUS`.

## Ported pages (H-021)

`PORTED_PAGES` (environment variable of the inbox, comma-separated URL paths such as `/taken,/skills`; default `/,/jobs,/job,/draft,/run,/research,/memory,/search,/skills,/ssh,/taken,/task,/briefs`)
lists the pages that the TypeScript frontend has taken over. For a GET on a listed path the inbox sends
`frontend/dist/index.html`; its built assets are served under `/app/` from `frontend/dist` (override the folder with
`FRONTEND_DIST`). URLs and notification links stay valid. If a listed path has no `frontend/dist/index.html`, a warning goes to the
journal and the answer is a 503 (`/`, `/jobs`, `/job/<name>`, `/draft/<id>`, `/run/<id>`, `/research`, `/ssh`, `/taken`, `/task/<id>`), so run `scripts/21-inbox.sh` to build the frontend.
Tests: `UiControllerTest` (Java).

Build on the box: `scripts/21-inbox.sh` (rerun line lists `frontend`) copies `frontend/` to a staging folder and runs
`npm ci --ignore-scripts` and `npm run build` there as a throwaway user (`systemd-run`, `DynamicUser`, unit
`homelab-frontend-build`; its own state folder is the only writable path, `ProtectSystem=strict`). Never as root. Root
then copies `dist` to `/usr/local/lib/homelab/frontend/dist` (root-owned, 755/644, readable by `inbox-runner`) and checks
that `index.html` exists, is non-empty and is readable by the service; the script fails otherwise and installs nothing
from a failed build. The build needs network access to the npm registry.

## Structure and deploy (H-022 F12)

- **Backend:** the Spring Boot backend `backend/` (the Python server was removed in H-028 X2); the JSON API is described in
  `backend/openapi.yaml`. `frontdoor/` has the CSRF token and the Tailscale owner check, `read/` and `core/` the data of every
  page and the routes. There is no HTML rendering except the small error page.
- **Frontend:** TypeScript in `frontend/`, built once (`npm run build`, or `./mvnw -Pui package`) into `frontend/dist`; the backend serves
  `index.html` for every page path and the assets under `/app/`. The stylesheet and fonts are in `dist/assets/`, under `/app/`.
- **Deploy:** the inbox is part of this repo, so `scripts/21-inbox.sh` is the deploy: one build (frontend, as a throwaway
  user), the unit `homelab-inbox-backend` serving the built UI. Host and port come from the environment: `INBOX_HOST` (default
  `::`, all interfaces; ufw and Tailscale limit who gets in) and `INBOX_PORT` (default `8105` from `config/inbox.conf`);
  `FRONTEND_DIST` overrides the build folder. No new `repos.conf` line, unit, `services.conf` link or port is needed:
  the homelab page already links itself.

## Kitt acts on its own (H-036)

A section on the homelab page (`frontend/src/pages/own.ts`, below the Kitt card) with the switch "Kitt acts on its own"
(a form like the other switches, `POST /discord/kitt_acts/on|off`, 303 to `/#kitt`; off by default, nothing but this
button turns it on), the usage-limit line (reached, not reached or not known, and when it resets; pushed over the overview's stream) and the first-time setup: tick the Home
Assistant entities that mean you are home and choose what "after dark" means (after sunset, or from a set time). The page
reads `GET /api/own` and `GET /api/own/candidates` and saves with `POST /api/own/setup` (CSRF token as for every JSON call;
`backend/.../own/OwnController.java`). `GET /api/overview` has `switches.kitt_acts`. Kitt reads the same values through
its door (`docs/kitt.md`, "Acts on its own: the box side"). Tests: `OwnActionsTest`, `ResearchRoutesTest`.

## Push streams (H-031)

Changing data is pushed to the page as server-sent events (`text/event-stream`), extending the pattern of the Home page
(`GET /api/home/events`, `docs/home.md`). The backend does not look for changes on a timer: the code that writes a task, a
job run, a draft, a job file, a brief status or a log line calls `ChangeBus.publish` right after the write
(`backend/.../push/`), and `PushStreams` reacts to it. The only timer is the keep-alive below, which reads nothing.
`GET /api/live`, `/api/tasks`, `/api/jobs-page`, `/api/briefs`, `/api/log/<key>` and the reads of one job, draft or run stay as
plain reads. Contract: `backend/openapi.yaml`.

**One stream per tab.** A tab opens only the stream of the page it shows: the task page opens the log stream, the overview,
tasks, jobs, briefs and research pages their own page stream, and a job, draft or run page the stream of that one item. The page
of a local run opens the log stream once the run has started; the run's own stream waits meanwhile and resumes, with the current
state, when the log is done. A hidden tab closes its stream and opens it again when it becomes visible
(the first event is then the current state).

| Endpoint | Events | Fed by |
|---|---|---|
| `GET /api/stream/log/t<id>`, `r<id>` or `f1` | `lines`, `done`, `error` | a line written to the log; the task or run changing; forge's own stream (`f1`) |
| `GET /api/stream/overview` | `state` (body of `/api/live` plus `usage_limit` and `forge`), `home` (body of `/api/home/state?client=homelab`) | tasks, job runs, job files, the Claude usage limit and forge changing; the home state changing (Home Assistant, an action, a switch) |
| `GET /api/stream/tasks` | `state` (body of `/api/tasks`) | tasks changing |
| `GET /api/stream/jobs` | `state` (body of `/api/jobs-page`) | job runs, drafts, job files and tasks changing |
| `GET /api/stream/briefs` | `state` (body of `/api/briefs`) | a brief's status and tasks (builds) changing |
| `GET /api/stream/research` | `state` (body of `/api/research`) | job runs and tasks changing |
| `GET /api/stream/job/<name>` | `state` (body of `/api/job/<name>`), `gone` | job files, job runs and tasks changing |
| `GET /api/stream/draft/<id>` | `state` (body of `/api/draft/<id>`), `gone` | drafts changing |
| `GET /api/stream/run/<id>` | `state` (body of `/api/run/<id>`), `gone` | job runs and tasks changing |

**One item (`ItemStreams`).** The job, draft and run streams exist only while somebody has that item open. An item that does not
exist is a 404. When it is deleted the stream sends `gone` and closes, and the client does not reconnect. The page draws each
state with `reconcile()` (`frontend/src/dom.ts`): only the parts whose data changed are drawn again, in place, so typed text, focus
and scroll stay. A job file that changes while its text is being edited is not overwritten: the page says that it changed.
Tests: `ItemStreamsTest`, `frontend/e2e/job-live.spec.ts`.

**The Home card follows the overview stream.** The Home card on the overview has no stream of its own: it renders the `home`
events of the overview's subscription on the shared client (`frontend/src/stream.ts`). The backend sends one at once on
connect and one whenever `HomeController` pushes a change; the open stream counts as a listener of Home Assistant's
websocket (`docs/home.md`). It follows the home permission of client `homelab`, and the `state` events (live list) are
unaffected by it.

**Forge.** The backend holds one connection to forge's own `GET /api/stream` (`backend/.../forge/ForgeFeed.java`), made at
the first question and shared by every page. It keeps the state and the last 1000 log lines, and publishes each change on
the `ChangeBus`; the Forge card, forge's row under "Running now" and its log follow. A lost connection, or 40 s without even
a keep-alive, makes forge "not reachable" and is tried again after 1 s, 2 s, 4 s ... up to 30 s, and at once after Start or
Stop. A forge without that stream (404) can't push, so it is asked every 10 s instead, and the stream is tried first each time.

**State on connect.** Every stream sends the current state at once, so a page opened after a change shows it. A page stream
sends one `state` event; the log stream sends all lines after the resume position (all of them on a first connect), in
events of at most 500 lines. A page stream sends a new `state` event only when the data differs from the last one it sent.

**Resume (the log).** The `id` of every `lines` and `done` event is the number of log lines sent so far, which is also the
line to resume from. After a reconnect the client sends `Last-Event-ID: <id of the last event it got>` (an `EventSource`
does this itself; `?from=<id>` is the same for a client that cannot set a header) and gets exactly the lines after it:
every line once, none twice. When the task or run has finished and all lines are sent, the server sends `done`
(`{"next", "done": true, "detail"}` with the final page data of the task or run) and closes the stream; the client closes
it too and does not reconnect. A page stream has no ids: after a reconnect its first event is the current state, so it
also shows what changed while the client was away.

**Keep-alive.** Every 10 s the server writes a comment line (`:keep-alive`) on every open stream (`push.keep-alive-seconds`,
0 turns it off). A client that has seen nothing, not even a comment, for 25 s treats the connection as dead, closes it and
reconnects; this also catches a connection that died silently (a locked phone, a dropped network).

**Reconnect.** A client reconnects with a growing delay, capped at 30 s (for example 1 s, 2 s, 4 s, 8 s, 16 s, 30 s, 30 s
...), and starts again from 1 s after a connection delivered an event. After the backend restarts a page is live again
within 35 s.

**Access.** The streams are under `/api/`, so they get the same front-door check as the pages: only the owner's own
devices on the tailnet (`FrontDoorFilter`). A caller who may not open a page gets a 403 `{"error": ...}` and nothing is
streamed. An unknown log key is a 404, a `Last-Event-ID` that is not a number a 400.
