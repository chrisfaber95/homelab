# Projecten op de box (F-018)

The box keeps a list of repos. A commit on `main` is deployed only once its CI is green on GitHub (H-030, "CI gate"
below); the box asks GitHub itself, every 10 minutes or after a hint. A repo that is a service is then built and
restarted. The box makes outgoing connections only, apart from the one webhook path (next section).

## The flow: webhook, CI gate, slow poll (H-030)

1. **Webhook = a hint.** GitHub posts `push` and `workflow_run` events to `https://<node>.ts.net/github-webhook`. That
   path is the **one written exception to "nothing reachable from the internet"**: Tailscale Funnel
   (`changes/0014-webhook-funnel`) forwards exactly that path to the receiver (`bin/homelab-webhook`, `127.0.0.1:8140`,
   own account, `docs/webhook.md`). Any other path or port on the Funnel address gets no answer from the inbox, the
   homelab page or any app; those stay tailnet-only. The receiver checks `X-Hub-Signature-256` (HMAC-SHA256 with the
   secret in `/etc/homelab/webhook-secret`, written once by `changes/0013-webhook-secret`, 0600, owner
   `homelab-webhook`, in no repo, log or status output), a size limit and the event type, and takes only the repo
   name from the payload.
2. **The hint** makes `homelab-deploy` check that repo at once (`homelab-deploy hint <repo>`).
3. **The CI gate** asks GitHub itself for the commit on `main` and its Actions runs; only green is deployed (below).
4. **Safety net**: a poll of every repo every 10 minutes (`POLL_SECONDS` in `config/deploy.conf`) with the same gate,
   so a lost webhook only delays a deploy. This replaces the 20-second `git ls-remote` poll.

**F-018's open question, answered (H-030):** F-018 left "near-instant needs a push channel" open. The push channel is
this GitHub webhook through the one Funnel path; it only says *when to look*, never *what to deploy*. Chris chose it
(2026-11-28) over a CI job that joins the tailnet, an outbound relay or a CI-gated poll alone.

```
GitHub main + Actions runs ──(every 10 min or on a hint: API, read-only token)──> CI gate
                                    │ green (or no workflow)
                                    ▼
                                    /srv/homelab/repos/<name>      deploy clone = that commit
                                                                   │ git archive
                                                                   ▼
                                                     /srv/homelab/releases/<naam>/<commit>  bouwen (npm / compose build)
                                                                   │ current -> <commit>
                                                                   ▼
                                       compose: rootless Docker van deploy   service: homelab-app-<naam>.service
```

## De lijst

`config/repos.conf` in deze repo, één regel per repo: `<naam> <owner/repo> <soort>`.

| Soort | Wat de box doet |
| --- | --- |
| `sync` | alleen een deploy-clone bijhouden (bijvoorbeeld scripts) |
| `compose` | het compose-bestand in de root bouwen en starten in de rootless Docker van het account `deploy` |
| `service` | met een `package.json`: `npm ci` en `npm run build`; dan `homelab-app-<naam>.service` herstarten |

A `service` repo that is not a plain npm project (Rust, a client in a subfolder) gets a build script in this repo:
`deploy/<name>.build`. homelab-deploy runs it with `bash` as `deploy`, in the new release, instead of the npm default,
with `BUILD_CACHE=/srv/homelab/cache/<name>`: a directory that survives releases (for example cargo's target dir), so a
new commit only compiles what changed. The script copies what the unit runs into the release. `deploy` has its own
stable Rust toolchain (`scripts/18-projects.sh`). The script lives here, next to the unit, so how the box builds and
runs a repo is decided in this repo, not by the app's authors (forge, for its world). The build itself still runs the
app's own code (npm scripts, cargo build scripts), exactly like the npm default does.

Changing a repo from `sync` to `compose` or `service` builds and starts its current commit in the next round, without
a new push: a repo with no release on disk does not count as deployed.

**Toevoegen**: een regel erbij, commit, PR, mergen naar `main`. Binnen een minuut staat de deploy-clone er.
- `compose`: publiceer poorten in de reeks **8100-8199**. Die laat ufw alleen via `tailscale0` door, en rootless
  Docker gaat niet om ufw heen. Bind bij voorkeur aan het Tailscale-adres (`"100.85.70.34:8109:3000"`).
  In gebruik: 8101 claude-dashboard, 8102 ntfy, 8103 bevestigpagina, 8104 overzicht, 8105 inbox/dashboard,
  8106-8108 visualshopping, 8109 f1-dashboard, 8110 Home Assistant, 8111 sdlc-studio (via `tailscale serve`;
  the app itself on 127.0.0.1:8112), 8113 pixel-quest (via `tailscale serve`; the app itself on 127.0.0.1:8114), 8120 forge (Tailscale address),
  8121 kitt (the gate in the inbox, HTTPS, Tailscale address; the adapter itself on 127.0.0.1:8122, `docs/kitt.md`),
  8123 ashfall-world (Tailscale address), 8130 inbox backend (H-023; 127.0.0.1 only, `docs/inbox-backend.md`).
  Kijk bij twijfel met `ss -ltn`.
  Zet `restart: unless-stopped` in het compose-bestand; na een reboot start homelab-deploy de containers ook zelf.
- **A compose repo with a secret** (a database password, an API key): it does *not* go in the repo, and a `.env` next
  to the compose file does not help either, because every commit is unpacked into a fresh release
  (`git archive`) and takes the file with it. Put it in `/etc/homelab/<naam>.env` instead (`ENV_DIR` in
  `config/deploy.conf`), mode 600 for the account `deploy`. Is it there, then homelab-deploy runs compose with
  `--env-file` on it, which fills both `${VAR}` in the compose file and, through `environment:`, the containers.
  Writing it is a root action, so it goes in a `changes/`-script that generates the value once and then leaves it
  alone (see `changes/0006-pixel-quest-env-and-serve`). `/etc/homelab` is in `config/backup.list`, so a restore
  brings the secret back. Repos without such a file are started exactly as before.
- `service`: also add a unit `deploy/<name>.service` to this repo (see `deploy/claude-dashboard.service`). After the
  merge, `homelab-admin` runs `scripts/18-projects.sh` as root, which installs the unit (`docs/admin.md`, "Install
  scripts after a merge"). Until then the status says `is niet geïnstalleerd`; after the script the box retries
  within 30 minutes.

**Weghalen**: de regel eruit en mergen. De dienst stopt (`compose down`; de images gaan weg, volumes blijven; of de
unit stopt) en de deploy-clone en releases worden verwijderd. De unit van een service haal je weg met `deploy/<naam>.service` eruit en
het script opnieuw.

## Sync en deploy

- The account `deploy` runs `homelab-deploy run` as the service `homelab-deploy`. Every round (`POLL_SECONDS` in
  `config/deploy.conf`, 600 = 10 minutes; this replaces the 20 s poll with `git ls-remote`) every repo goes through
  the CI gate. If the commit passes, the clone is fetched and reset to exactly that commit. Only `main` is synced.
- **CI gate** (H-030). For each repo the box asks the GitHub API (read-only token) which commit `main` is and which
  GitHub Actions runs that commit has; a commit, branch or CI result never comes from anywhere else. All runs
  succeeded: deploy. A run failed, or CI hasn't finished 30 minutes after the commit: that commit is
  skipped and the previous version keeps running (red CI sends one ntfy message naming the repo and the run, never
  twice for the same commit; that is kept in the state file, so it survives a restart). While CI is still running the
  commit waits for the next check. A later commit that passes is deployed even if an earlier one was skipped. A repo
  with no workflow in `.github/workflows/` on that commit is deployed as before and its status says "no CI". Let CI
  run on `push` to `main` too: a repo that never did so is judged by the runs of the merged pull request.
- **Cancelled CI run** (HL-6): says nothing about the code, so the status is "not judged" with the run's link; the
  previous version keeps running and the deploy check stays green. The box starts that run again once per commit. When
  GitHub refuses (the token needs **Actions: Read and write** for this) or it is cancelled again, one ntfy message
  says so and the commit waits for you.
- **Hint**: `homelab-deploy hint <repo>` asks for an immediate check of that one repo (a file in `state/_hints/`
  holding only the name; any local user may drop one, only the loop reads it). A name that is not in
  `config/repos.conf` changes nothing (exit 1). A hint never carries a commit or CI result: the box asks GitHub for
  everything itself. A webhook receiver (a later task of H-030) calls it; the 10-minute poll catches a lost hint. Per
  repo the state file holds `last_hint_at`, `last_check` (`at`, `sha`, `trigger` = `hint` or `poll`) and `last_found` (the same fields, for the
  first check that saw the current commit), so `homelab-health` (`webhook-miss`, `docs/monitor.md`) can tell whether a
  new commit was announced or only found by the poll.
- Een gewijzigde commit van een `compose`- of `service`-repo wordt een release: `git archive` naar
  `/srv/homelab/releases/<naam>/<commit>`, daar bouwen, en dan `current` naar die release laten wijzen.
- **Build mislukt**: er verandert niets, de vorige versie draait door. Na 30 minuten probeert de box het één keer per
  half uur opnieuw (een tijdelijke npm-storing lost zo vanzelf op), en een nieuwe push gaat altijd door.
- **Start mislukt** (compose: een container komt niet op binnen 120 s; service: de unit draait na 15 s niet meer; both: no good answer within
  `HEALTH_WAIT_SECONDS` (60) on the app's address in `config/health-urls.conf`, HL-6):
  `current` gaat terug naar de vorige release en die wordt opnieuw gestart. Die commit wordt niet nog eens geprobeerd.
- Per ronde hoogstens één deploy; daarna wordt eerst alles weer gesynct, zodat een lange build de rest niet ophoudt.
- De box bewaart de draaiende en de vorige release. Na een geslaagde compose-deploy ruimt hij images op die nergens
  meer bij horen (`docker image prune`, in de Docker van `deploy`).
- Na een reboot: de rootless Docker van `deploy` en `homelab-deploy` starten via systemd (linger), en
  `homelab-deploy` doet `compose up` voor elke compose-repo. Services zijn gewone systemd-units.

### The parts of `homelab-deploy`

`bin/homelab-deploy` only starts `python/homelab_deploy/cli.py`; `service.py` puts the parts together and each one gets
what it needs through its constructor. A new kind of repo is a class in `kinds/`, listed in `service.py` and `repo_list.py`.

| File | Job |
| --- | --- |
| `cli.py`, `config.py`, `status_report.py` | command line, settings, `homelab-deploy status` |
| `loop.py`, `round.py`, `hints.py` | when to look, and one round: check every repo, then at most one deploy |
| `repo_list.py`, `repo_check.py`, `removal.py` | `config/repos.conf`, the check of one repo, a repo that left the list |
| `commit_gate.py` | which commit may be deployed, and the message when one may not |
| `repo_sync.py`, `releases.py` | the deploy-clones, the releases and `current` |
| `rollout.py`, `app_health.py` | one deploy, and the way back when it doesn't start or answer |
| `kinds/` | how a `sync`, `compose` or `service` repo is built, started and stopped |

## Status

```
homelab-deploy status
```

Per repo: the commit that runs (with its message), when the last sync was, and the result of the last deploy, with
the error if it failed. Below that the CI line for the newest `main` commit: *waiting for CI*, *skipped, CI failed*
(with the link to the run), *deployed*, or *no CI*, and when the last check was (`poll` or `hint`). Exit 1 if a sync or
deploy fails or the sync loop is silent (for the F-020 health alerts). Logs: `journalctl -u homelab-deploy`, `journalctl -u homelab-app-<naam>`.

## Deploy-clones en dev-clones

| | Deploy-clone | Dev-clone |
| --- | --- | --- |
| Waar | `/srv/homelab/repos/<naam>` (van `deploy`) | `~/dev/<naam>` (van jou of van `claude`) |
| Wie wijzigt | niemand: de sync zet hem altijd terug op `origin/main` | jij, Claude |
| Sync | ja | nooit: sync kijkt alleen in `/srv/homelab` |

- **Jij**: VS Code → Remote-SSH → `homelab` → `~/dev/<repo>` (`git clone` met je eigen login). Node 24 staat
  systeembreed (`/usr/bin/node`).
- **Claude**: werkt in `/home/claude/dev/<repo>`, met zijn eigen rootless Docker (`docker` werkt zonder sudo en
  zonder de groep `docker`). Claude pushes branches and opens a PR. On the product repos Claude merges its own PRs
  (rules in `claude/CLAUDE.md`); on homelab you merge. Then the box deploys.
  Een globale pre-push-hook weigert pushes van Claude naar `main` (GitHub kan dat voor privé-repo's zonder Pro niet
  afdwingen).

## Terugdraaien

Push een revert naar `main` (`git revert <commit>`, PR, mergen). De box deployt die als een gewone nieuwe commit.
Er is geen apart rollback-commando: wat draait is altijd een commit op `main`, of de vorige als de nieuwste faalde.

## Toegang

- De diensten zijn alleen via het tailnet bereikbaar: ufw laat 8100-8199 alleen via `tailscale0` door.
- The token of `deploy` (`/etc/homelab/github-deploy-token`, readable only by `deploy`) is a read-only fine-grained
  token on all repos with these permissions: **Contents: Read-only** (clone, and read the workflow files),
  **Actions: Read-only** (the runs of a commit, for the CI gate; Read and write only if the box should start a cancelled
  run again by itself, HL-6) and **Metadata: Read-only** (always on). Nothing
  more; the script checks that GitHub refuses a push with it. Without Actions: read the runs call gets a 403 and the
  box deploys nothing (a sync error in the status). If it expires, `homelab-deploy status` shows a sync error for every repo: make
  a new token, put it in the file (`sudo install -m 600 -o deploy -g deploy /dev/stdin
  /etc/homelab/github-deploy-token`, paste, Ctrl+D) and restart `homelab-deploy`.
- **Internet exception (H-030):** the only thing reachable from the internet is `/github-webhook` through Tailscale
  Funnel on 443 (`changes/0014-webhook-funnel`; Funnel must be allowed for this one node in the tailnet policy,
  `nodeAttrs` `funnel`). The change refuses if anything else is served on 443 or funneled, and checks afterwards
  that the funnel config is exactly that one handler. Check by hand: `tailscale serve status --json` has one
  `AllowFunnel` key (`:443`) with one handler `/github-webhook`; `homelab-exposure` on the box reports it. Off: run
  `changes/0014-webhook-funnel/revert.sh`.
- **Webhooks on GitHub (H-030):** `scripts/30-github-webhooks.sh` creates or updates the webhook on every repo in
  `config/repos.conf` (a repo listed twice gets one): URL `https://<node>.ts.net/github-webhook` (from `tailscale status`),
  content type `json`, the secret of `/etc/homelab/webhook-secret` (never printed or put in a command line), events
  `push` and `workflow_run` (what the receiver accepts), active, SSL verification on. It reads each repo's hooks first and
  only creates or patches when something differs, so a second run changes nothing; GitHub never returns a secret, so a
  rotated secret is noticed through a hash in `/var/lib/homelab/github-webhooks.state` (root, 0600). Run:
  `sudo bash /var/lib/homelab/repo/scripts/30-github-webhooks.sh`. Its `homelab-rerun` line lists `config/repos.conf`, so
  after a merge that adds a repo `homelab-admin` runs it again and the new repo gets its hook (the very first run is a
  baseline only, run it by hand once, after `changes/0013-webhook-secret`). Test: `tests/test_github_webhooks.py` (fake API).
- **A second token for this**, never the deploy token: `/etc/homelab/github-webhook-token` (root, 0600, first line), a
  fine-grained token on all repos in `config/repos.conf` with **Webhooks: Read and write** and **Metadata: Read-only**
  (nothing else). The read-only deploy token above can't manage hooks (GitHub answers 403/404 and the script fails per repo).
- The red-CI ntfy message uses `/etc/homelab/deploy-ntfy-token` (`changes/0012-deploy-ntfy-token`).

## claude-dashboard

Draait als `homelab-app-claude-dashboard.service` onder het account `claude`, vanuit de release (die `claude` niet kan
wijzigen). Hij ziet Claudes sessies op de box en kan Claude-sessies starten in `~/dev` van claude
(`PROJECTS_ROOT`). Omdat hij Claude laat handelen, draait hij in LAN-modus: HTTPS met login per apparaat, op
`https://homelab:8101` (het certificaat is zelfondertekend; je browser waarschuwt de eerste keer).

It also lists the live sessions of inbox tasks (account `inbox`, project label `inbox`): read-only, without
transcript or tokens. `scripts/21-inbox.sh` installs `homelab-inbox-sessions.path` and `.timer`, which copy
`/var/lib/inbox/.claude/sessions/*.json` (never the `.key` files) as `inbox` into `/var/lib/inbox-sessions/sessions`
(group `claude`, on every change and once a minute), and `CLAUDE_EXTRA_DIRS` in `deploy/claude-dashboard.service`
points the dashboard there. An ACL on the original folder doesn't work: Claude Code chmods it to 0700 on every start.

**Een apparaat koppelen** kan alleen vanaf de box zelf (de vrijstelling "this PC": loopback). Vanaf Windows:

```
ssh -N -L 18101:127.0.0.1:8101 homelab
```

Laat dat venster open (met `-N` is er geen prompt; de tunnel draait zolang het venster open is). Neem niet 4777: dat
is de poort van de dashboard op je pc, en dan opent `ssh` de tunnel niet (alleen een regel `bind ... 4777` als
waarschuwing). Open dan `https://localhost:18101` (https, de browser waarschuwt voor het certificaat): daar ben je
"this PC" en maak je een apparaat aan, met een token of een QR-code voor
je telefoon. Daarna logt dat apparaat in op `https://homelab:8101`.

**Let op**: net als op de pc kan elk proces op de box via loopback een apparaat aanmaken, en dus Claude laten handelen.
Op de box zijn dat ook de builds van gedeployde repo's (`npm ci` draait als `deploy`). Claude heeft geen sudo, maar kan
wel bij alles van het account `claude`. De gegevens van de dashboard (apparaten, certificaat, `commands.log`) staan in
`/home/claude/.local/share/claude-dashboard`.

## visualshopping-server

De webshop van Coop Lubbers: de klant-app op **`http://homelab:8107`** (`visualshopping-client`, repo
`Client-portfolio`), de API op `http://homelab:8106/api/v1/` (`visualshopping-server`, repo
`Visualshopping-Server-portfolio`, met MySQL en de productcatalogus). nginx in de client stuurt `/api/` door naar
8106, dus app en foto's staan op één adres. De database bouwt zich bij de eerste start op uit `db/` in de server-repo
(ongeveer een minuut; de API verbindt pas bij een verzoek, zodat `compose up --wait` niet op de import wacht).
Mollie en mail staan uit: afrekenen werkt niet.
De werknemers-app staat op **`http://homelab:8108`** (`visualshopping-werk`, repo `Werknemers-portfolio`), met
inloggen als `demo@example.com` / `demo1234` (rol Admin, uit `db/06_demo.sql` van de server; op de bestaande
database gezet door `changes/0003-visualshopping-demo`).

- **Productfoto's** (854 MB, 9.340 bestanden) staan niet in git. Ze staan in `/home/claude/data/coop-lubbers/public`
  (herkomst en kopiëren: README in `homelab-data/databases/coop-lubbers`). `changes/0002-visualshopping-fotos` kopieert
  ze naar de volume `visualshopping-server_public`. Na een herbouw: eerst de map terugzetten, dan die change opnieuw
  (`apply.sh` aanpassen, bijvoorbeeld de datum in een commentaarregel, want een change draait één keer).
- **Database opnieuw opbouwen** (na een wijziging in `db/`), als `deploy` in `/srv/homelab/releases/visualshopping-server/current`:
  `docker compose -p visualshopping-server down`, `docker volume rm visualshopping-server_db`, `docker compose -p
  visualshopping-server up -d`. Geen `down -v`: dat wist ook de volume met foto's en uploads.

## forge (H-015)

An autopilot (`chrisfaber95/forge`, private) that scouts an idea, designs it, builds it as PRs in a repo of its own,
reviews and merges them, and moves on, inside hard limits. `service` repo: `homelab-app-forge.service`
(`deploy/forge.service`) runs `python3 -m forge` from `/srv/homelab/releases/forge/current/src`.

- **Address**: **`http://homelab:8120`**, bound to the Tailscale address `100.85.70.34` (forge refuses `0.0.0.0`);
  ufw's 8100-8199 rule on `tailscale0` covers it. Its page shows what it does, its ideas, repos used (of 3), the
  allowance share, the log, open PRs and merged features.
- **While it works**: as long as forge runs it stands in **Nu bezig** on the homelab page, like an inbox task: the
  project it is on, what its `claude -p` child is doing this second, and **Log tonen** for its log (the inbox
  follows forge's `GET /api/stream` over one connection and pushes the row, the card and the log on to the page;
  `docs/dashboard.md`, "Push streams"). The status sentence at the top says "Forge bouwt aan ...". Annuleren is
  not there: forge is stopped with its own Stop.
- **Out of tokens**: forge pauses until the window resets and then carries on with the same brief, so a build that
  ran into the limit is not lost and not marked failed. Its page and the pause reason name the time it goes on.
- **Start and Stop**: the **Forge** block on the homelab page (`http://homelab.tail4eb878.ts.net:8105`, next to
  Services) calls forge's `POST /api/start` and `POST /api/stop` through the inbox (`backend/.../proxy/ForgeController.java`,
  `FORGE_URL` in `config/inbox.conf`). Stop ends running work within 5 minutes with state saved. **After any service
  restart or reboot forge is stopped**, whatever it did before; press Start again.
- **Account and files**: `scripts/25-forge.sh` creates the account `forge` (`HOME=/var/lib/forge`, the state and the
  clones in `work/`) and copies `config/forge.env` to `/etc/forge/env` once (no secrets; the limits are edited
  there, then restart the service). `scripts/18-projects.sh` calls it before it installs the unit. State in
  `/var/lib/forge`; `config/backup.list` keeps `state.json` and the logins.
- **The GitHub login has its own folder**, `/var/lib/forge-github` (`GH_CONFIG_DIR` in the unit), outside forge's home:
  the `claude -p` sessions forge starts get no login and can't read that folder. `scripts/25-forge.sh` copies a login
  from the old place (`/var/lib/forge/.config/gh`) and removes the old one only when the running forge uses the new
  folder. Git's settings for forge are `config/forge.gitconfig`, installed as root's `/etc/forge/gitconfig`.
- **Secrets**: forge scans every commit with `gitleaks` before it pushes. `scripts/25-forge.sh` installs the version of
  `config/claude.conf` in `/usr/local/bin`. Without it, or when it fails, forge pushes nothing and reports a fault.
- **A fault** is something forge can't solve by waiting (an expired Claude login, no gitleaks). `homelab-health` shows it
  as WARN. Exit code 2 means a setting or the state file can't be used: the unit then stays down instead of restarting.
- **Build tools for its projects**: `scripts/25-forge.sh` also installs a C toolchain, Rust (Ubuntu's `rustup`; the
  stable toolchain lives in `/var/lib/forge/.rustup`, update it with `sudo -u forge -H rustup update` from `/`) and
  PostgreSQL. PostgreSQL listens on its **unix socket only** (`listen_addresses = ''`, set before the
  package is installed in `/etc/postgresql-common/createcluster.d/` and again in the cluster's
  `conf.d/homelab-socket-only.conf`): no TCP port, so nothing to reach from the LAN, the tailnet or a container. The
  role `forge` logs in over the socket as itself (peer authentication, no password) and may create and drop its own
  databases; forge's builds and tests use those. Their contents are test data and are not in the backup.
- **Logins, once, by hand** (they need your browser): `sudo -iu forge` is not possible (nologin shell), so use
  `sudo -u forge -H bash`, then cd out of your own home first, then install the Claude CLI there (`curl -fsSL https://claude.ai/install.sh | bash`), run
  `claude` and log in, and run `GH_CONFIG_DIR=/var/lib/forge-github gh auth login` for the GitHub account that owns
  `chrisfaber95/` (it needs to create private repos and PRs there; answer no to "Authenticate Git", that is set up). There is no Claude API key anywhere. Without the logins forge starts but its
  builds fail and show up in its log.
- **Repos**: forge never registers its own project repos in `config/repos.conf` and never writes to a repo it did
  not create. It only opens two kinds of PR here, which you merge: this Start/Stop block and link, and per finished
  web project one PR with its deploy line and page link (written in forge, not yet called by its cycle). Its world,
  `ashfall-world`, was added by hand: see below.
- **What the inbox expects of forge**: `python3 -m forge` from `src/`, `FORGE_BIND_HOST`, `FORGE_PORT` and
  `FORGE_STATE_DIR`, and the endpoints `GET /api/state` (`status` or `running`, plus `step`, `project`, `activity`,
  `started_at`, `paused`, `pause_reason`, `paused_until`, `fault`), `GET /api/log?from=<sequence>` (`lines`, `next`,
  `running`), `GET /api/stream` (events `state`, `change` and `log`; without it the inbox asks the two above every 10 s),
  `POST /api/start` and `POST /api/stop`. If a name changes, change `ForgeController.java` with it;
  a missing field only empties its part of the row.
- **After a rebuild**: run `scripts/18-projects.sh`; the account, config and unit come back, the code comes from the
  deploy, and a restore brings the state and logins back. Without a restore, do the logins again.

## ashfall-world (H-015)

Forge's own world (`chrisfaber95/ashfall-world`, private): a seeded archipelago that keeps running by itself, with a
calendar, settlements and a chronicle. A Rust server (axum, sqlx) runs the simulation, keeps it in PostgreSQL and serves
the TypeScript client. Forge builds it; the box runs `main` of it, so every merge forge makes is live within a minute
plus the build (the first build compiles every dependency: several minutes; later ones reuse the cache).

- **Address**: **`http://homelab:8123`**, bound to the Tailscale address `100.85.70.34` only. ufw's 8100-8199 rule on
  `tailscale0` covers it.
- **Build**: `deploy/ashfall-world.build` (here, not in the app repo): `npm ci` and `npm run build` in `client/`, then
  `cargo build --release --locked -p ashfall-server` with the target dir in `/srv/homelab/cache/ashfall-world`, and the
  binary copied to `bin/` of the release. No database is needed to build.
- **Unit**: `deploy/ashfall-world.service` as the account `ashfall` (no login, no home), not as `forge`: the world's
  server never sees forge's Claude and GitHub logins. On SIGTERM it commits the current tick and exits; on start it
  catches up on the ticks it missed (at most 1440).
- **Database**: `ashfall` in the local PostgreSQL that `scripts/25-forge.sh` set up (unix socket only, no TCP port).
  `scripts/27-ashfall.sh` (called by `18-projects.sh`) makes the role `ashfall`: it logs in as itself over the socket
  (peer authentication, no password), owns only the database `ashfall` and can't create others. It is separate from
  the role `forge`, so forge's builds and tests can't touch the live world. Migrations run at every start.
- **Not backed up.** A file copy of a live PostgreSQL is not reliably restorable (the same as pixel-quest). The world is
  seeded, so losing the database regrows the same map; what is lost is its history (ticks, populations, the
  chronicle) since the first start. The fix, if it matters: a nightly `pg_dump ashfall` to a file in
  `config/backup.list`.
- **Start over** (a new world): as root, `systemctl stop homelab-app-ashfall-world`, `runuser -u postgres -- dropdb
  ashfall`, `bash scripts/27-ashfall.sh`, `systemctl start homelab-app-ashfall-world`.
- **After a rebuild**: `scripts/18-projects.sh` brings back the toolchain, account, database and unit; the code comes
  from the deploy.

## kitt (H-018)

The OpenJarvis frontend in KITT colours (`chrisfaber95/kitt`, private): a cockpit for the box. `service` repo:
`homelab-app-kitt.service` (`deploy/kitt.service`) runs `npm start`, the adapter on `127.0.0.1:8122`. The address is
**`https://homelab.tail4eb878.ts.net:8121`**, the gate in the inbox, which serves HTTPS with a Tailscale certificate (renewed by a timer, `docs/kitt.md`, "HTTPS") and answers only your own tailnet devices; plain HTTP on that port no longer answers. Since H-036 it keeps one state file (`/var/lib/kitt`, `StateDirectory=kitt`: its standing permissions, rules and action log; in `config/backup.list`), see `docs/kitt.md`, "Own actions on the box". Its Agents page (Sessions and Jobs tabs, H-040) gets its data over SSE through the gate, which streams unbuffered and has no read timeout on an open connection; no change to the unit, port or `services.conf` link was needed (`docs/kitt.md`, "Through the gate"; `docs/kitt-sessions.md`). All of it, the permission list and the switch:
`docs/kitt.md`.

## Herbouwen op een lege box

1. Checklist stap 0-12, dan de scripts van stap 13 (health check, LLM).
2. `sudo bash /home/claude/homelab/scripts/18-projects.sh` (vraagt om het read-only token).
3. Als `claude`: `bash /home/claude/homelab/scripts/18-claude.sh`.
4. `homelab-deploy status`: alle repo's uit de lijst staan er binnen een paar minuten, en de dashboard draait.

## f1-dashboard

Live F1 timing page for Chris alone. `service` repo (`chrisfaber95/f1-dashboard`): the box runs `npm ci`, `npm run build`
and then `homelab-app-f1-dashboard.service` (`deploy/f1-dashboard.service`, `DynamicUser`, `npm start`). It listens on the
Tailscale address only, port 8109: **`http://homelab:8109`** (the server refuses `0.0.0.0`; ufw allows 8100-8199 only via
`tailscale0`). Starts on boot like every service.

- `/etc/f1-dashboard/env` (root, 0600) holds `F1_SOURCE=live` on a fresh box: the service connects to the live feed and needs a token.
  `changes/0004-f1-dashboard-config` creates it, and an empty `/etc/f1-dashboard/token`, because the unit always loads the
  credential `LoadCredential=f1-token:/etc/f1-dashboard/token`. It never overwrites existing files.
- Token: put the F1TV token in `/etc/f1-dashboard/token` (`docs/feed-authentication.md` in the app repo) and restart
  `homelab-app-f1-dashboard`. Until then the feed keeps reconnecting with reason `auth`. To play the fixture without a
  login, set `F1_SOURCE=replay` in the env file and restart.
- Assumption: the app starts with `npm start` and reads `HOST`/`PORT` (as in its own `docs/deployment.md`). If the
  status says the unit keeps failing, check the start script.
- Token from the page: the token dialog saves a pasted token in `/var/lib/f1-dashboard/token`
  (`F1_TOKEN_UPLOAD_FILE`, service-private). It wins over `/etc/f1-dashboard/token` until it expires, and needs no
  restart. The form only works with `F1_SOURCE=live`.

## sdlc-studio (H-013)

Idea-to-scaffold generator and portfolio demo (`chrisfaber95/sdlc-studio`). `service` repo: the box runs `npm ci`
and `npm run build` (backend and Vue frontend), then `homelab-app-sdlc-studio.service` (`deploy/sdlc-studio.service`,
account `sdlc-studio`), which runs `node backend/dist/main.js`. One process serves the built UI and the API.

- **Address**: **`http://homelab:8111`**. The app listens on `127.0.0.1:8112` only; `tailscale serve`
  (`changes/0005-sdlc-studio-serve`) publishes it on the tailnet at 8111. Serve listens on the Tailscale addresses
  only, and it is never `tailscale funnel` (the change refuses if any funnel is on). tailscaled answers serve ports
  inside the tunnel, so ufw does not filter 8111 and `ss -ltn` never shows it; the Tailscale ACLs decide who reaches
  it. The LAN can't: nothing listens there.
- **Owner and visitors**: serve adds the `Tailscale-User-Login` header, and the app trusts it from loopback only.
  `chrisfaber95@github` (`SDLC_OWNER_IDENTITIES` in the unit) is the owner and can generate. Anyone else on the tailnet
  sees the example projects read-only; the server refuses their writes (403). Mark a project as an example in the
  app to show it to visitors.
- **Generation**: through the LLM router on `127.0.0.1:8018` (caller `sdlc-studio`; idea and requirements on tier
  `easy`, the rest on `hard`, i.e. Claude allowance). No API key.
- **State**: the database `sdlc_studio` in the box's PostgreSQL (unix socket, no password), made by
  `scripts/34-sdlc-studio.sh`; the app makes its own tables. In the nightly backup. The old SQLite file is imported once, at
  the first start of a release that can do that, and kept in `/var/lib/homelab/sdlc-studio-sqlite` for 30 days after.
- **`/new-project` from a terminal**: needs an owner token. Put `SDLC_OWNER_TOKEN=<random>` in `/etc/sdlc-studio/env`
  (root, 0600), restart `homelab-app-sdlc-studio`, and give the skill `SDLC_URL=http://127.0.0.1:8112` and the same
  token.
- **Publish to GitHub**: put `SDLC_GITHUB_TOKEN=<token>` (and `SDLC_GITHUB_OWNER=<org>` for an organisation) in
  `/etc/sdlc-studio/env` and restart `homelab-app-sdlc-studio`. Without it the publish form says publishing is off.
  Prefer a fine-grained token (repository create, contents write, workflows) over the `gh` token. The unit allows
  outbound traffic for this (api.github.com). The token is not in this repo: after a rebuild without a restore, put
  it back by hand.
- **After a rebuild**: the serve config is in tailscaled's state, which `config/backup.list` keeps, so a restore
  brings it back. Rebuilt without a restore: rerun `changes/0005-sdlc-studio-serve` (change a comment line).
- **Trust**: the app trusts the identity header from loopback, so any process on the box can act as the owner on
  `127.0.0.1:8112` (like the "this PC" exemption of claude-dashboard). Fine while every account on the box is trusted.

## Home Assistant (H-008)

Home Assistant Container, pinned (`ghcr.io/home-assistant/home-assistant:2026.10.4`), defined in `compose.yaml` in the
root of this repo. `config/repos.conf` lists this repo a second time as `homeassistant ... compose`, so the box runs it
in the rootless Docker of `deploy` like any compose project (`restart: unless-stopped`; after a reboot
`homelab-deploy` runs `compose up` again). Upgrade by changing the tag in a PR; take a backup first.

- **Address**: `http://homelab:8110`, published as `100.85.70.34:8110` only (never `0.0.0.0`), so only the tailnet
  reaches it. No proxy in front, so no `trusted_proxies`. The phone app uses the same URL over Tailscale.
- **Network**: bridge. In rootless Docker `network_mode: host` is not the box's network, so it gives no extra LAN
  reach, and it would drop the per-port bind. A bridge NATs outgoing traffic onto the LAN: local control of the bulbs
  (unicast, e.g. Tuya TCP 6668) works, discovery by broadcast does not. Give each bulb a fixed IP and add it by hand.
- **State**: `/srv/homelab/data/homeassistant/config` (owned by `deploy`, 0700, created by `scripts/18-projects.sh`).
  It is outside the repo and the releases, so redeploys keep it, and it is in `config/backup.list`: the devices,
  scenes, automations, users and Home Assistant's own secrets cannot be rebuilt from git. Restore with
  `homelab-backup restore`, then the deploy brings the container back.
- **First start**: open the page and create the owner account (Home Assistant stores it in the config volume).
  No secret is in the repo; keep tokens (for example the f1-dashboard's long-lived token) under `/etc/homelab`.
- **Check**: `bin/homelab-exposure` (`--static` for just the definition) asserts that every published port is on the
  Tailscale address in 8100-8199, that nothing listens on another address, and that the LAN address refuses the port.
  It also covers the router, search API and homelab page (see `docs/search.md`, "Exposure check").
- Setup guide for the bulbs (Tuya Local, scenes, automations, measurements): `docs/home-assistant.md`.
- Not done yet (rest of H-008): the bulbs themselves and the access token for the f1-dashboard.

### HACS and pinned custom integrations (H-008)

`config/hacs.pins` lists HACS and every integration installed through it, each with release URL, version and sha256
(start: HACS 2.0.5, Tuya Local 2026.10.0). `scripts/23-hacs.sh` (root; rerun automatically when the file changes)
downloads exactly those zips, verifies the sha256 and copies them into `custom_components/` of the config volume.
Already installed pins are skipped. To add or upgrade an integration: change the line in a PR (version, URL and sha256
together), merge, then restart Home Assistant once. Do not update from inside HACS: that would drift from the pins.

- **GitHub token**: HACS needs a GitHub login. This is a **one-time manual step**, and the account is Chris's choice
  (the repo never picks one): Settings > Devices > Add integration > HACS, then approve the device code on
  github.com/login/device. HACS keeps the resulting token in `.storage/` of the config volume (in the backup, not in
  git). A public-repo-only token is enough; use an account you do not mind giving HACS.
- **Download token (optional)**: `scripts/23-hacs.sh` reads a token from `/etc/homelab/hacs-github-token` (first line,
  root 0600; override with `HACS_GITHUB_TOKEN_FILE`) only to avoid GitHub's anonymous rate limit. It is passed to curl on
  stdin, never printed or logged. The names `hacs-github-token` and `*.token` are in `.gitignore`.
- **Rotate**: create a new token on GitHub, write it to the file (`sudo install -m 600 /dev/stdin
  /etc/homelab/hacs-github-token`, paste, Ctrl-D), then revoke the old one on GitHub. For HACS' own login: in Home
  Assistant remove the HACS integration, add it again and approve a new device code, then revoke the old authorisation
  at github.com/settings/applications.

## pixel-quest (H-014)

Pixel-art browser adventure with a shared world (private repo `chrisfaber95/pixel-quest`), in `config/repos.conf` as
`compose`. Address: `http://homelab:8113`, tailnet only.

- **Why `serve` and not a direct port.** `tailscale serve` on 8113 proxies to the app on `127.0.0.1:8114`
  (`changes/0006-pixel-quest-env-and-serve`). The container publishes on loopback only, never on the LAN or the
  Tailscale address — and it must not, because tailscaled binds the Tailscale address for 8113 itself, so the two
  would collide. Postgres has no published port.
- **HTTP now, HTTPS prepared.** Plain HTTP on the tailnet, with `COOKIE_SECURE=0` (Chris's choice, 2026-11-07, so the
  game could run). WireGuard still encrypts the traffic; what is missing is TLS between the browser and `serve`.
  `tailscale serve --https` needs HTTPS Certificates on for the tailnet — an admin-console action
  (`tailscale status --json | jq .CertDomains` must not be `null`), and enabling it publishes the hostname in the
  public Certificate Transparency logs. The switch is written and waiting: `changes/0007-pixel-quest-https`.
  Do not set `COOKIE_SECURE=1` while 8113 is HTTP: a browser never sends a `Secure` cookie over `http://`, so signing
  in fails with no error anywhere.
- **Secret.** `POSTGRES_PASSWORD` (plus `PORT`, `BIND_ADDR` and `COOKIE_SECURE`) lives in
  `/etc/homelab/pixel-quest.env`, mode 600 for the account `deploy`; see "A compose repo with a secret" above. Never
  change the password: Postgres applies it only when it initialises the `pgdata` volume, so a new one locks the box
  out of the existing data.
- **State.** The compose volume `pixel-quest_pgdata` holds profiles, PIN hashes, progress and the shared world. The
  migrations run at start, so after a rebuild there is nothing to do as long as the volume is there.
- **Not backed up yet.** The volume is *not* in `config/backup.list`: `homelab-backup` copies files while everything
  keeps running, and a file-by-file copy of a live Postgres data directory is not reliably restorable. The way to do
  it is a nightly `docker compose -p pixel-quest exec -T db pg_dump -U pixelquest pixelquest` to a file and that file
  in `config/backup.list`. Until that exists, losing the volume means losing the players' progress.
- Check with `homelab-deploy status`, `ss -ltn` and `tailscale serve status`.
