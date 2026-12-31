# homelab

The old desktop (i7-4790K, 16 GB, GTX 1080 8 GB) as a headless Ubuntu box for a local LLM, projects and Claude Code.
For now it runs on the old laptop (7th gen i7, 24 GB, GTX 1050 Mobile 2 GB) while the desktop's PSU is broken; after
that the SSD (250 GB) moves to the desktop.

The why and what are in the briefs: the private repo `chrisfaber95/product`, folder `homelab/` (VISION, ROADMAP, briefs
F-016 to F-024 and H-NNN, research), cloned at `~/dev/product`. New features are designed there (`docs/briefs.md`).

Current state, next work and things the user still has to test: `STATUS.md` (and `CHECKLIST.md`). Testing tips per
part load automatically from `.claude/rules/` when you work on that part.

## Rules

- Language: write everything new in English (docs, CLAUDE.md, CHECKLIST, comments, UI text, messages, commit
  messages, PRs). Existing Dutch text stays as it is; don't translate it unless asked. Rewriting a section anyway?
  Then write it in English. The inbox's prompts, PR texts, page texts and notifications (and those of
  `homelab-admin` and `homelab-monitor`) are English since 2026-11-29: Claude ends with `DONE:`,
  `ANSWER:`, `QUESTION:` or `REFUSED:` and writes `MEMORY:` and `SKILL-PROPOSAL:` blocks, and the parsers still accept
  the Dutch ones (`KLAAR:`, `GEHEUGEN:`, ...). Keep stored words and routes (`voorkeuren/`, `feiten/`, `algemeen`,
  `/taken`, ...) unchanged: live data depends on them.
- You run as `claude`, without sudo. Never ask for sudo or a password. Root changes (F-019, `docs/admin.md`):
  - On the list (service start/stop/restart, install a package from Ubuntu, open/close a tailnet port, security
    updates): do it yourself with `homelab-admin <action> --reason "..."`. Needed permanently? Also put it in
    `config/machine.conf` (via a PR); `homelab-admin status` reports what is still missing there.
  - Everything else: `changes/<NNNN-name>/apply.sh` (first comment line = summary; optionally `revert.sh`) in a PR.
    After the merge the box runs it, with a safety net for firewall and network. Run the `change-reviewer` agent
    before opening a PR with a change.
  - Installing or rebuilding a component: a script in `scripts/`. Its `# homelab-rerun: <root|claude|manual>
    <path>...` line lists every repo path it installs. After a merge that changes one of them, `homelab-admin` runs
    it again (`docs/admin.md`). A new script needs that line too, or the user has to run it by hand.
  Write scripts idempotent, with `set -euo pipefail`, without prompts on a re-run, and let them check for themselves
  that they worked.
- Everything on the box must be rebuildable from this repo: every change is in `CHECKLIST.md`, in a script, in
  `changes/` or in `config/machine.conf`. A change you don't record no longer exists after a rebuild.
- Nothing reachable from the internet. From the LAN only SSH; services only via Tailscale. **One written exception
  (H-030):** the GitHub webhook path, `https://<node>.ts.net/github-webhook`, through Tailscale Funnel
  (`changes/0014-webhook-funnel`), forwarding to the receiver on `127.0.0.1:8140` (`docs/webhook.md`). Nothing else:
  no other path, port or service goes through Funnel; the inbox, the homelab page and every app stay tailnet-only.
- ufw also filters the tailnet (Tailscale runs with `--netfilter-mode=nodivert`); a new service gets its own
  `ufw allow in on tailscale0 to any port <p>` rule. Docker ports bypass ufw: bind them to `127.0.0.1` or to the
  Tailscale address. Run the `exposure-checker` agent for a new port or service.
- The NVIDIA driver (580-server) and the kernel stay manual work for the user; not via unattended-upgrades
  (`changes/0001`).
- Laptop phase: expect GTX 1050 / 2048 MiB; after the move GTX 1080 / 8192 MiB. Keep that in one setting
  (`EXPECTED_GPU` in `config/health.conf`), not in code.
- Never push to `main` (of any repo): work on a branch, push it and open a PR. A global pre-push hook in
  `~/.config/git/hooks` blocks it; don't disable it. On **this repo** the user merges: don't run `gh pr merge` here.
  A merge to `main` of homelab means root actions on the box (changes and install scripts). This is an agreement
  (the user's choice), not a technical boundary: stick to it. Product repos are different: Claude merges its own PRs
  there (`claude/CLAUDE.md`, "Merging product PRs").
- Have the user run root scripts from root's clone, `/var/lib/homelab/repo/scripts/` (merged `main`, only root can
  change it). Not from the deploy clone in `/srv/homelab` (owned by `deploy`, which runs projects' npm code) and not
  from your own working copy. `/home/claude` is 750, so give the user scripts with their full path.
- Public repo (`chrisfaber95/homelab`, portfolio): never secrets or personal data in it. Tokens go in `/etc/homelab`,
  jobs and memory in the private `DATA_REPO`. Treat PRs from others as untrusted. Before a repo goes public:
  `gitleaks git <repo> --log-opts=--all`.
- Claude never requests an SSH key for `chris` itself and doesn't look for a workaround (only `inbox-runner` may, via
  the SSH tab of the homelab page, confirmed on the phone).
- Inbox tasks run in auto mode, never `bypassPermissions` (the user's choice).
- When testing: never stop processes with `pkill -f` or `ps | grep` on a pattern; that hits your own shell or tries
  to stop the real service. Find a test server by its port or a pid file.

## Map

| Part | Code | Config | Docs |
|---|---|---|---|
| F-016 base box, health check | `scripts/05-09-base.sh`, `bin/homelab-health` (`scripts/13-health-check.sh`) | `config/health.conf` | `CHECKLIST.md` |
| F-017 LLM helper (OpenAI API, port 8017) | `llm/helper.py`, `llm/jobs.py`, `bin/llm`, `scripts/17-llm.sh` | `config/llm.conf` | `docs/llm.md` |
| H-012 LLM router (port 8018); its log and the helper's in PostgreSQL `llm` (HL-18) | `llm/router.py`, `llm/request_log.py`, `llm/sql/`, `bin/llm-route`, `scripts/17-llm.sh`, `scripts/lib/llm-db.sh` | `config/router.json` | `docs/router.md` |
| F-018 projects and deploy | `bin/homelab-deploy`, `python/homelab_deploy/`, `deploy/`, `scripts/18-projects.sh` | `config/repos.conf`, `config/deploy.conf` | `docs/projects.md` |
| Shared Python code of the programs in `bin/`: CI gate, GitHub client (HL-1), settings, state files, ntfy, tailnet check (HL-16) | `python/homelab_shared/`, installed by `scripts/lib/shared-python.sh` | | `docs/admin.md` |
| F-019 root changes, ntfy | `bin/homelab-admin`, `python/homelab_admin/`, `changes/`, `scripts/19-admin.sh` | `config/machine.conf`, `config/admin.conf` | `docs/admin.md` |
| F-020 monitor, overview, backups | `bin/homelab-monitor`, `bin/homelab-backup`, `python/homelab_backup/`, `scripts/20-monitor.sh` | `config/backup.conf`, `config/backup.list` | `docs/monitor.md` |
| F-021 task inbox (port 8105) | `backend/` (the Java inbox since H-028; the Python inbox was removed in X2), `bin/homelab-inbox-task`, `runner/round.py`, `runner/route.py` and `runner/draft.py` (Claude work as process contracts, H-025 R1/R2; `runner/SCHEMA.md`), `scripts/21-inbox.sh` (accounts, runners, task script), `scripts/27-backend.sh` (jar and unit) | `config/inbox.conf` | `docs/inbox.md` |
| H-016 conversation (store in Java since H-024 M4, client permissions, loopback door) | `backend/src/main/java/dev/homelab/inbox/conversation/`, `.../door/` (loopback door) | `config/clients.json` | `docs/conversation.md` |
| H-040 sessions and jobs over SSE for kitt (`/api/sessions/stream`, `/api/jobs/stream`, transcripts) | `backend/.../sessions/`, `door/KittStreams.java`, `door/KittDoor.java` | `KITT_ASSIST_HOME`, `INBOX_SESSIONS_DIR` | `docs/kitt-sessions.md` |
| H-018 kitt (cockpit app: unit, gate on the tailnet, door for its adapter) | `deploy/kitt.service`, `backend/.../door/{KittGate,KittDoor}.java` | `config/clients.json` (client `kitt`), `config/inbox.conf` (`KITT_*`) | `docs/kitt.md` |
| H-016 Discord bot (separate service, own account and venv, outward only) | `discord-bot/` (`bot_core.py` behaviour, `bot_commands.py`, `bot_relay.py`, `bot_run.py` discord.py glue, `requirements.txt` with hashes), `scripts/26-discord-bot.sh`, `systemd/homelab-discord-bot.service` | `/etc/homelab/discord-bot.env` (not in the repo) | `docs/discord.md` |
| H-023 inbox database (PostgreSQL `inbox`, socket only, beside the old inbox) | `scripts/28-inbox-db.sh` | | `docs/inbox-db.md` |
| F-022 jobs and skills, H-017 catalogue (`agents/`; job files written in Java since H-024 M6: `backend/.../jobs/`, Java also reads the clone and runs the scheduler) | `backend/.../jobs/`, `backend/.../core/`, `agents/` | `config/inbox.conf` | `docs/jobs.md` |
| F-023 memory (writes in Java since H-024 M5: `backend/.../memory/`, Java also reads the clone) | `backend/.../memory/` | `config/inbox.conf` | `docs/memory.md` |
| H-012 search (index in PostgreSQL `search` since HL-19, query and answer, MCP tool, Search tab) | `search/`, `search/sql/`, `bin/homelab-search`, `bin/homelab-search-mcp`, `scripts/24-search.sh`, `systemd/homelab-search-*`, `backend/.../proxy/SearchController.java` (tab proxy) | `config/search.json` | `docs/search.md` |
| H-033 voice service (speech-to-text and speech for kitt's voice mode, loopback only, audio never written to a file) | `voice/` (`voice_engine.py`, `voice_server.py`), `scripts/31-voice.sh`, `systemd/homelab-voice.service` | `config/voice.json` | `docs/voice.md` |
| H-015 forge (Start/Stop on the homelab page, service) | `backend/.../proxy/ForgeController.java`, `deploy/forge.service`, `scripts/25-forge.sh` | `config/forge.env`, `config/inbox.conf` | `docs/projects.md` |
| F-024 homelab page (JSON API in Java, contract `backend/openapi.yaml`; TypeScript frontend built to `frontend/dist`, served by the Java inbox) | `backend/.../frontdoor/`, `backend/.../read/`, `frontend/` (SCSS stylesheet and fonts in `frontend/src/styles/`) | `INBOX_PORT`, `FRONTEND_DIST` (env) | `docs/dashboard.md` |
| H-023 Spring Boot backend, the inbox (service `homelab-inbox-backend`; owns 8105 and 8121 since the H-028 cut-over; also the one-off `import-sqlite` command) | `backend/` (`pom.xml`, `mvnw`, `src/`), `scripts/27-backend.sh`, `systemd/homelab-inbox-backend.service` | `BACKEND_HOST`, `BACKEND_PORT` (env, `config/inbox.conf`) | `backend/README.md`, `docs/inbox-backend.md` |
| H-024 reads and stores moved to Java (M1: `/api/overview`, `/api/live`, `/api/log/*`; M2: `/api/skills`, `/api/memory`, `/api/memory/e/*`; read-only, no store switched, M5: the memory writes and the memory clone are Java's) | `backend/src/main/java/dev/homelab/inbox/read/`, `backend/src/test/` | `INBOX_CONFIG_DIR` (unit) | `docs/inbox-backend.md` ("Overview, live and log reads (M1)", "Skills and memory reads (M2)") |
| H-026 inbox core in Java (K1: task store, scheduler, recovery, limits; K4: briefs, planner, brief review, handoff; K6: jobs, research, agent catalogue, job page data; K7: chat actions, approvals, kitt door, gate; effects behind interfaces, real ones with `CORE_EFFECTS=live`) | `backend/src/main/java/dev/homelab/inbox/core/`, `backend/src/main/java/dev/homelab/inbox/door/`, `bin/homelab-backend-heap` (K9: heap measurement) | `core.scheduler.enabled` (`CORE_SCHEDULER_ENABLED`) | `docs/inbox-backend.md` ("Core in shadow"), `docs/inbox-test-coverage.md` (every Python test and its Java equivalent) |
| H-028 built UI in Java (W5a: `/`, `/app/*`; `./mvnw -Pui package` builds jar and UI together) | `backend/src/main/java/dev/homelab/inbox/core/UiController.java`, `read/EmbeddedUi.java` | `FRONTEND_DIST`, `BACKEND_HOST`, `BACKEND_PORT`, `INBOX_FRONT_DOOR_ENABLED` | `docs/inbox-backend.md` ("The built UI in Java"); staging unit `homelab-inbox-staging` on 8125: `changes/0010-inbox-staging`, `docs/inbox.md` ("Staging the Java inbox"); X1b cut-over (Java owns 8105 and 8121): `changes/0011-inbox-java-cutover`; X2 removed the Python inbox, `docs/inbox.md` ("Cut-over to the Java inbox") |
| H-019 home service (picked list, state and actions on Home Assistant; the only place that talks to it) | `backend/src/main/java/dev/homelab/inbox/home/` | `config/clients.json` (`home` per client), `config/inbox.conf` (`HOME_*`), token `/etc/homelab/home-token` | `docs/home.md` |
| H-001 briefs: build, review, handoff | `backend/.../core/` (`Briefs`, `BriefRounds`) | `config/inbox.conf` | `docs/briefs.md` |
| H-035 box events (what kitt speaks about: task, build, job, brief, PR merged, deploy, health; fake event feed) | `backend/src/main/java/dev/homelab/inbox/events/` | `events.watch-seconds` | `docs/events.md` |
| H-039 stock list (what is at home; chat corrections in the one conversation, `GET /api/stock`) | `backend/src/main/java/dev/homelab/inbox/stock/`, `door/ChatActions.java` (`plainMessage` hook) | `kv` key `stock:items` | `docs/stock.md` |
| H-039 dinner plan (generator, rules, dish marks, Sunday job, approve, swap, shopping list; model stubbed in tests) | `backend/src/main/java/dev/homelab/inbox/meal/`, `door/ChatActions.java` (`attachMeals`, `attachPlan` hooks), `door/KittDoor.java` (`/api/meals/*`), `announce/Announcer.java` (`speakPlanReady`) | `kv` keys `meal:marks`, `meal:history`, `meal:plan`, `meal:job`, `meal:evening`; `MEAL_PLAN_DAY`, `MEAL_PLAN_TIME`, `MEAL_EVENING_TIME` in `config/inbox.conf` | `docs/meals.md` |
| H-035 announcer (grouping, cap, quiet hours, greeting, Discord routing, offers, the morning briefing and the persona; the stream kitt subscribes to) | `backend/src/main/java/dev/homelab/inbox/announce/`, `door/KittStreams.java`, `discord-bot/bot_relay.py` (filter) | `announce.window-seconds`, `KITT_PUBLIC_URL`, `briefing_time` (kitt setting) | `docs/announcer.md` |
| Claude's skills, agents, plugins, global CLAUDE.md | `scripts/18-claude.sh`, `claude/agents/`, `claude/CLAUDE.md` | `config/claude.conf` | `STATUS.md` |

The inbox is the Spring Boot backend in `backend/` (`docs/inbox-backend.md`). Packages under `backend/src/main/java/dev/homelab/inbox/`:
`core` (task store, scheduler, recovery, effects, briefs, jobs, research), `door` (chat and kitt doors, the kitt gate), `frontdoor`
(tailnet owner check, CSRF, public connector, SSH), `read` (page data, settings, embedded UI), `proxy` (search and forge),
`conversation`, `memory`, `jobs`, `gitstore`, `runner` (the contract with `runner/*.py`), `db` (Flyway, one-off imports). The Claude work runs as
Python processes in `runner/` (`runner/SCHEMA.md`). `docs/inbox-test-coverage.md` maps the removed Python tests to the Java tests.

Addresses: Tailscale `homelab` = `100.85.70.34`; homelab page and inbox `http://homelab.tail4eb878.ts.net:8105`
(8104 redirects there); ntfy on port 8102 (topic `homelab`); claude-dashboard on `https://homelab:8101`.
Deploy clones live in `/srv/homelab/repos`, your own dev clones in `~/dev`. You can't read system service journals
(no `adm` group): look in `/srv/homelab/state/`.

## Build kit

Agents and skills added for brief H-012 (LLM router and local search); full list with sources and refs in `.claude/kit.md`.
- `backend-developer` (agent): server-side work, endpoints, service hardening. Skills `build-endpoint`, `harden-service`.
- `code-simplifier`, `comment-analyzer`, `pr-test-analyzer`, `silent-failure-hunter`, `type-design-analyzer` (agents, pr-review-toolkit): review a PR before it is opened.
- `webapp-testing`, `frontend-design` (skills): test a local web UI with Playwright; design the Search panel/tab.
- `mcp-builder` (skill): build the MCP tool Claude sessions call for search. Its `npx` runs (MCP inspector, `@modelcontextprotocol/codemod`) need Chris's go-ahead first; do not run them on your own.
- `router-tiers` (skill, written for H-012): tiers, backends, escalation, usage log, how callers declare a tier.
- `search-corpus` (skill, written for H-012): chunking, metadata, secret scrubbing, incremental re-indexing.
- `test-automator`, `documentation-engineer`, `code-reviewer` (agents) with skills `write-tests`, `coverage-gaps`, `fix-flaky-tests`, `write-docs`, `sync-docs`: tests, docs and review.

Added for brief H-016 (chat with the box, and Discord):
- `chat-clients` (skill, written for H-016): the one conversation in the inbox, how a client (Discord, later Jarvis) reads and writes it and gets its permissions, the two-step approval with confirm.
- `discord-bridge` (skill, written for H-016): rules for the Discord bot: owner-only check on every message and button, DM only, length limits, slow answers, what is scrubbed before it leaves the box, token and switches.

Added for brief H-017 (agents: deep research, delivery and a catalogue):
- `job-delivery` (skill, written for H-017): how a job file names where its result goes, what counts as nothing to report, the catalogue and the file format of a catalogue agent, the repo watcher.
- `research-reports` (skill, written for H-017): what a research report must contain: a source for every claim, private search before the web, quick and deep modes, how to say nothing was found, limits of a run.

Added for the inbox split (plan: `docs/architecture/inbox-split.md`):
- `architect` (agent): where code belongs and the contracts between frontend (TypeScript), backend (Spring Boot) and Python runners; writes plans in `docs/architecture/`.
- `frontend-developer` (agent): the frontend in TypeScript, against the JSON API of the plan.
- `api-database-engineer` (agent): the REST API and the PostgreSQL database of the Spring Boot backend (Flyway migrations, the SQLite import, the OpenAPI contract).

Added for brief H-019 (Home: a Home Assistant front in kitt, the homelab page and chat):
- `home-actions` (skill, written for H-019): the picked list, the fixed set of home actions, per-client permission and off-switch, the Home Assistant token in `/etc/homelab`, and what is logged.
- `home-chat-intent` (skill, written for H-019): how the local model turns a chat message into one allowed home action, asking when unsure, and the test phrases.

Added for brief H-031 (push live data instead of polling):
- `live-updates` (skill, written for H-031): server-sent events: one stream per tab, current state on (re)connect, backoff, dead connections, resume without gaps, access checks, testing against the e2e mock.

Added for brief H-033 (voice mode in kitt):
- `voice-intents` (skill, written for H-033): spoken intents (home, ask, status, approve), what goes to the local model and what to Claude, the voice-approval rails (own switch off by default, read-back, spoken yes, 30 s), the recorded test phrases.
- `voice-audio` (skill, written for H-033): audio stays on the box and is deleted after transcription, the loopback-only voice service, HTTPS for kitt, the latency budget and per-step measurement, test recordings, voices.
- `devops-engineer` (agent, plugin devops) with skills `ci-pipeline`, `containerize`: CI, Dockerfiles, compose and build scripts, written and checked locally; it never deploys. Delegate with the packages or services, the required check names and the target environment.
- `frontend-tester` (agent, plugin playwright) with skills `setup`, `write-test`, `run-tests`, `debug-test`: Playwright browser tests on localhost (for example, no request to another host during a voice turn). Delegate with what to test and whether running is authorized. The plugin's Playwright MCP server (`.mcp.json`) was not installed, so its browser tools are absent: it falls back to reading the code and marks selectors "unverified".
- These agents name their skills with a plugin prefix (`devops:ci-pipeline`, `playwright:write-test`); here they are project skills without the prefix. Their results may end with Handoffs: route an entry only to an installed agent, and never grant authorization Chris has not given.

Added for brief H-035 (Kitt speaks first):
- `kitt-persona` (skill, written for H-035): kitt's character (polite British butler, dry, never servile, no jokes on failures that need Chris), example lines in English and Dutch.
- `proactive-speech` (skill, written for H-035): event kinds, grouping, daily cap, quiet hours, never twice, kitt open versus Discord, the "Kitt speaks up" switch, the briefing, one-tap offers and the fake event feed.

Added for brief H-036 (Kitt acts on its own):
- `standing-permissions` (skill, written for H-036): which actions can be learned, the never-alone list (locks, alarm, heating), asking after 3 yeses in 30 days, telling afterwards with undo and "stop doing that", the one action log, the "Kitt acts on its own" switch, no task cap but stop at Chris's own usage limit, no API usage, and the tests that nothing runs without a permission.
- `habit-patterns` (skill, written for H-036): the weekly Claude pass over anonymised Home Assistant history and presence (only the picked list, neutral labels, mapping kept on the box), at most 3 proposals in the morning briefing, a rule only after Chris's yes, tests with fake history.
- `standing-orders` (skill, written for H-036): a typed or spoken rule becomes a trigger and an action: what's allowed, the read-back and confirm, refusals with a reason, English and Dutch test phrases.

Added for brief H-037 (Kitt converses and always speaks):
- `conversation-sessions` (skill, written for H-037): one continued Claude session per conversation, the idle rule (45 minutes, editable), summary into the second brain inbox with a fallback, the New conversation control, tests with a fake clock.
- `voice-latency` (skill, written for H-037): measuring delay to first sound for Piper and Kokoro (cold and warm, 10 runs or more, medians) and how to report it in the PR.

Added for brief H-038 (Kitt idea mode):
- `idea-runs` (skill, written for H-038): the idea run's prompt (what is left out and put in), web-only permissions, Opus, time budget, stop, delivery, earlier summaries only when they matter, tests with a fake model and clock.
- `intent-routing` (skill, written for H-038): quick answer, lookup run or idea run, the trigger words, English and Dutch test phrases per route, wrong guesses.

Added for brief H-039 (Kitt plans dinner):
- `meal-plan-rules` (skill, written for H-039): the weekly plan: 4 dinners and a fixed Friday takeaway, portions for one, nothing spicy, no repeat within 3 weeks, favourites and "never" dishes, the nearly-empty-cupboard flag, what each dinner shows, swap and approve, the shopping list, tests with a fake model.
- `pantry-stock` (skill, written for H-039): the stock list: typed or spoken corrections, ticked items added, cooked dinners removed, the evening "Did you make the ...?" question, tests with a fake clock.
- `api-designer` (agent, plugin api) with skills `design-api`, `write-openapi`, `review-api-change`: design and specify the new endpoints (plan, swap, approve, stock, shopping list) before they are implemented; it does not write handlers. Its skills carry the plugin prefix (`api:design-api`); here they are project skills without it.

#### API design (snippet from the api plugin)

Delegate API design (new or changed endpoints, OpenAPI specs, compatibility checks) to the
`api-designer` agent from the `api` plugin, before implementing. In the delegation prompt,
include:
- the feature or endpoint, and who calls it
- the existing API conventions or spec file to match
- constraints: auth scheme, versioning rules, anything that must not break

The agent designs and specifies; it does not implement handlers unless you ask. It works on its
own; if it lists follow-ups (database, backend, tests, client), you decide who does them.

Handoffs: the agent's result may end with Handoffs entries (`to`, `why`, `task`, `context`,
`needs authorization`). Route an entry to the named agent only if that agent is installed (it is
in your list of available agents); otherwise do the work yourself or show it to the user. Never
grant authorization the user has not given; ask first.
- `architect-reviewer` (agent, with skills `review-design` and `decision-record`): review a design or write a decision
  record; read-only for code. Use for H-040's process-tree and SSE design questions.
- `session-control` (skill): stopping and resuming `claude` sessions from the box backend (H-040).
- `box-sessions` (skill): where sessions live, run records, SSE frames for sessions and jobs (H-040).
- `working-session` (skill, written for H-041): one long-lived claude process per conversation, messages and interrupt mid-run, one masked progress line per tool call, no time limit, usage-limit pause, the "Kitt may run work" switch and the merge tap.
- `result-followups` (skill, written for H-041): posting task, PR and CI results back into the conversation once, Discord results only, speaking under H-035's rules.

Added for brief H-042 (tasks wait for what they need):
- `task-contracts` (skill, written for H-042): provides/needs format of planned tasks, plan validation (automatic `after` links, one retry, then a visible failure), the read-main-first rule for chained tasks, and the reviewer check for calls to things not on main.

## Architecture review

Delegate design reviews (boundaries, coupling, data ownership, scalability, failure modes,
technology choices) and architecture decision records to the `architect-reviewer` agent from the
`architecture` plugin, when the task clearly matches. In the delegation prompt, include:
- what to review (files, a diff, or a description of the proposed design)
- the goals, constraints and any numbers the design must meet
- whether you want a decision record written (otherwise it only reports)

The agent is read-only for source code and reports findings with evidence and options. It works
on its own; if it lists follow-ups, you decide who does them.

Handoffs: the agent's result may end with Handoffs entries (`to`, `why`, `task`, `context`,
`needs authorization`). Route an entry to the named agent only if that agent is installed (it is
in your list of available agents); otherwise do the work yourself or show it to the user. Never
grant authorization the user has not given; ask first.
