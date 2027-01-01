# Machinewijzigingen door Claude (F-019)

Claude heeft op de box geen sudo en geen root-shell. Machinewijzigingen gaan langs twee wegen, allebei via de
root-dienst `homelab-admin`:

```
Claude ──homelab-admin <actie> --reason──> /run/homelab-admin.sock ──> homelab-admin (root)   direct pad: vaste lijst
Claude ──branch + PR: changes/NNNN-naam/apply.sh──> GitHub ──jij merget──> main
                                                                │  elke 30 s: fetch naar /var/lib/homelab/repo (van root)
                                                                ▼
                                                  CI on main green? then homelab-admin voert apply.sh uit ── vangnet ── health check ── ntfy
```

## Direct pad (zonder te vragen)

| Actie | Wat mag | Wat niet |
| --- | --- | --- |
| `service start\|stop\|restart <unit>` | elke bestaande `.service` | `ssh`, `tailscaled`, `ufw`, netwerk (`systemd-networkd`, `systemd-resolved`, `NetworkManager`), `dbus`, `polkit`, `systemd-logind`, `user@…`, `homelab-admin`, `ntfy` |
| `package install <naam>…` | pakketten (en hun afhankelijkheden) uit Ubuntu's eigen repo's | andere bronnen (Docker, NodeSource), kernel en NVIDIA, lokale `.deb`, opties, iets dat apt zou verwijderen |
| `port open\|close <poort>[/tcp\|udp]` | openen op `tailscale0`; sluiten wat `homelab-admin` zelf opende | poort 22, regels voor het LAN of andere interfaces, regels die niet van `homelab-admin` zijn |
| `security-updates` | openstaande updates uit `<release>-security` | kernel en NVIDIA (die worden overgeslagen en gemeld) |

Elke actie heeft een reden nodig (`--reason "..."`); die gaat met tijd, gebruiker, actie en resultaat naar het
logboek. Daarna draait `homelab-health`; faalt die, dan krijg je een melding. Een directe actie wordt bij een falende
health check niet teruggedraaid (een pakket terugdraaien is rommelig); je krijgt alleen de melding.

Waarom deze lijst: dit zijn de kleine dingen die anders op jou wachten, en geen ervan kan je buitensluiten. SSH,
Tailscale, de firewall buiten het tailnet en het netwerk staan er bewust niet op.

**Vastleggen.** Een pakket of poort dat blijvend nodig is, hoort in `config/machine.conf`
(`package <naam>`, `port <poort>/<proto>`). `homelab-admin` legt alles daaruit aan, ook na een herbouw. `homelab-admin
status` meldt elke directe wijziging die er nog niet in staat.

**Adding or removing an action**: a class in `python/homelab_admin/actions/` (with its protected list), listed in
`python/homelab_admin/service.py`, through a PR. The merge installs it.

## Goedkeuringspad (via een PR)

Alles wat niet op de lijst staat: firewallregels buiten tailnet-poorten, nieuwe of gewijzigde systemd-units,
netplan, DNS, Tailscale-instellingen, pakketten verwijderen.

1. Claude maakt `changes/<NNNN-naam>/apply.sh` (root, idempotent, `set -euo pipefail`; de eerste commentaarregel is
   de samenvatting), eventueel met `revert.sh` voor wat het vangnet niet zelf terugzet, en opent een PR.
2. Binnen een minuut krijg je een melding met de titel en een knop naar de PR.
3. **Mergen = goedkeuren.** Once CI on `main` is green ([below](#waiting-for-ci)) haalt `homelab-admin` main op in zijn eigen clone
   (`/var/lib/homelab/repo`, alleen root kan die wijzigen) en voert hij `apply.sh` uit.
4. Elke wijziging wordt één keer uitgevoerd. Een mislukte wijziging gaat pas opnieuw als `apply.sh` verandert.

## Waiting for CI

Since HL-1 a commit on `main` only reaches root's clone after its CI on `main` itself is green (`CiGate` in
`python/homelab_shared/ci_gate.py`, the same gate as `homelab-deploy` uses, in its strict form). Until then the box stays on
the previous commit, so nothing of the new one runs: no `changes/`, no install script, no `config/machine.conf`.

| CI on `main` | What the box does |
| --- | --- |
| Green | Uses the commit, within 30 seconds |
| Still running | Waits; `homelab-admin status` shows it |
| Red, or not finished after 30 minutes | Stays on the previous version and sends one message. A run that still turns green counts |
| No workflow in the commit, or every run skipped | Treated as red: nothing judged it |
| GitHub can't be asked | Stays on the previous version and asks again |

The green CI of the pull request is not enough: `main` can hold more than that pull request saw.

**Emergency**, when the box is broken and CI can't judge the repair: log in over SSH and run

```
sudo homelab-admin skip-ci <commit> --reason "why"
```

It lets through that one commit, and only when it is the newest on `main`. Only a sudo user can do this: the service
looks at who asks and refuses `claude` and `inbox`. It is in the change log as `skip-ci`.

## Protecting `main` on GitHub (HL-2)

A commit on `main` runs as root, so GitHub should refuse one that did not come from a pull request with green CI. The
ruleset is `config/github-ruleset-main.json`: a pull request (no approval needed), the CI jobs `checks`, `frontend` and
`backend` green, no force push and no deleting of `main`. Nobody bypasses it, Chris included.

**Turning it on (only Chris):** on GitHub open the homelab repo, Settings > Rules > Rulesets > New ruleset > Import a
ruleset, choose that file and press Create. Check: `gh api repos/chrisfaber95/homelab/rulesets` shows it.
**Off in an emergency:** the same page, set Enforcement status to Disabled.

What writes to homelab's `main` (searched on 2026-12-31): only merges of pull requests.

| Who | How | With the ruleset |
| --- | --- | --- |
| Chris, and a merge confirmed in kitt (`WorkGate`) | merge of a PR | works once CI is green |
| A setup PR when its build starts (`Briefs.mergeSetupPr`) | merge of a PR, before 2027 sometimes within a minute after it was opened | waits up to 15 minutes for the checks (`ChecksWait`) |
| Inbox tasks, skills, memory and jobs | their own branches or repos, never this `main` | not affected |
| A file edited on github.com and committed straight to `main` | direct commit (last: 2026-11-11) | refused: choose "Create a new branch" |

## Install scripts after a merge

A merge that changes an install script, or a file it installs, is also the approval to run that script again. Each
script in `scripts/` names its account and inputs in a header line:

```
# homelab-rerun: root bin/homelab-inbox-task ... config/inbox.conf ...
```

- **`root`** or **`claude`**: once the new main is in root's clone, `homelab-admin` runs the script as that account
  (root with `SUDO_USER=chris`; `claude` via `runuser` with its user session). It's the same flow as a change: a
  snapshot first, the [safety net](#vangnet) if the firewall, network or SSH changed, then `homelab-health` and a
  notification ("ran", "failed" or "Confirm"). A failed script only runs again when its inputs change again.
- **`manual`**: only a notification with the command to run yourself. These scripts are `05-09-base.sh` (SSH and
  firewall), `19-admin.sh` (it restarts `homelab-admin` itself) and `22-claude-chris.sh`. `19-admin.sh` only asks when the script
  itself changes: `20-monitor.sh` and `21-inbox.sh` already install `bin/homelab-admin` and its config, and
  `homelab-admin` then restarts itself.
- No header line: never run automatically.

| Script | Runs as | Inputs (besides the script) |
| --- | --- | --- |
| `13-health-check.sh` | root | `bin/homelab-health`, `config/health.conf` |
| `17-llm.sh` | root | `bin/llm`, `bin/llm-route`, `llm/`, `python/homelab_shared/settings.py`, `python/homelab_shared/tailnet.py`, `config/llm.conf`, `config/router.json`, `scripts/lib/shared-python.sh`, `scripts/lib/llm-db.sh`, `scripts/lib/postgres.sh`, `scripts/lib/old-files.sh` |
| `18-projects.sh` | root | `bin/homelab-deploy`, `python/`, `config/deploy.conf`, `deploy/` (new or changed units) |
| `18-claude.sh` | claude | `claude/`, `config/claude.conf` |
| `20-monitor.sh` | root | the `bin/` and `config/` files it installs |
| `21-inbox.sh` | root | the `bin/` and `config/` files it installs |
| `24-search.sh` | root | `bin/homelab-search`, `bin/homelab-search-mcp`, `search/`, `python/homelab_shared/tailnet.py`, `scripts/lib/shared-python.sh`, `config/search.json`, its three units, `scripts/lib/postgres.sh`, `scripts/lib/old-files.sh` |
| `27-backend.sh` | root | `backend/`, `systemd/homelab-inbox-backend.service`, `config/inbox.conf`; see `docs/inbox-backend.md` |
| `28-inbox-db.sh` | root | the script itself, `scripts/lib/postgres.sh`; see `docs/inbox-db.md` |
| `34-sdlc-studio.sh` | root | `scripts/lib/postgres.sh`, `scripts/lib/old-files.sh`; `18-projects.sh` calls it too |
| `05-09-base.sh`, `19-admin.sh`, `22-claude-chris.sh` | manual | |

Scripts run one at a time, in name order, never while a confirmation is open; the next change in `changes/` waits for it too. Prompts for a missing token or password
can't be answered (there is no terminal), so that run fails with a notification: run the script yourself once. The
first time `homelab-admin` sees a script, it only remembers its state and assumes you ran it. Results:
`homelab-admin changes` (kind `script`); `homelab-admin status` lists failed scripts.

Adding a script: give it the header line and list every repo path it copies. A forgotten path means a merge of that
file doesn't reach the box. `homelab-admin` runs scripts with `HOMELAB_RERUN=1`, so a script must never restart
`homelab-admin` when that is set: the restart would kill the run. `homelab-admin` restarts itself once the run has been
recorded, if the script replaced its program file. A run that stops anyway counts as failed ("interrupted") and isn't
retried in a loop.

**Shared Python code.** `python/` holds the code that several programs share (`homelab_shared`) and the parts of
`homelab-admin`, `homelab-deploy` (`docs/projects.md`), `homelab-backup` and `homelab-voice-bench`. A program's start file in
`bin/` finds it next to `bin/`. `scripts/lib/shared-python.sh` installs it next to `bin/`, in one step, and only
after the new programs start; otherwise the script stops and the installed version keeps running.

| In `homelab_shared` | For |
| --- | --- |
| `settings.py`, `json_file.py`, `clock.py` | `config/*.conf`, state files, times |
| `ntfy.py` | messages to the phone |
| `tailnet.py` | is an address on the tailnet, and an HTTP server that only answers loopback and the tailnet |
| `github.py`, `ci_gate.py`, `ci_rules.py` | GitHub, and whether a commit passed its CI |

**The parts of `homelab-admin`.** `bin/homelab-admin` only starts `python/homelab_admin/cli.py`; `service.py` puts the
parts together and each one gets what it needs through its constructor. A change to any of them is a new version, so the
service restarts itself after the install script.

| File | Job |
| --- | --- |
| `cli.py`, `client.py`, `config.py` | command line, its side of the socket, the settings |
| `machine.py` | what touches the box (commands, firewall, phone), and the pretend version for tests |
| `loop.py` | one round: main, `machine.conf`, `changes/`, `scripts/`, PR messages, daily summary |
| `approved_main.py`, `clone.py` | which commit of `main` may run, and root's clone |
| `requests.py`, `socket_server.py` | who may ask what on the socket |
| `direct_path.py`, `actions/` | the fixed list of the direct path |
| `changes.py`, `reruns.py`, `machine_list.py` | `changes/`, install scripts, `config/machine.conf` |
| `safety_net.py`, `snapshot.py`, `reachability.py` | the way back when something goes wrong |
| `confirmations.py`, `ssh_keys.py`, `confirm_desk.py`, `confirm_button.py`, `confirm_server.py` | what waits for Chris, and the Confirm button |
| `status_report.py`, `changes_report.py`, `daily_summary.py`, `pull_requests.py` | what Chris gets to see |

**Review accordingly:** after a merge and a green CI, changes to `bin/`, `deploy/`, `claude/` and `config/` are live within
a minute, just like `changes/`.

## Vangnet

Vóór elke goedgekeurde wijziging bewaart de box `/etc/ufw`, `/etc/netplan`, `/etc/ssh`, `/etc/systemd/resolved.conf(.d)`
en `/etc/systemd/network`. Is daar na `apply.sh` iets anders:

- De box kijkt zelf of Tailscale verbonden is, SSH luistert en de SSH-regel op `tailscale0` er nog is. Zo niet:
  meteen terug.
- Anders krijg je een melding: **binnen 5 minuten bevestigen**. Dat kan met de knop *Bevestig* in de melding (je
  telefoon maakt dan zelf een verbinding met de box over het tailnet, dus dat bewijst dat hij bereikbaar is) of via SSH
  met `sudo homelab-admin confirm <id>`. Bevestig alleen als SSH naar `homelab` echt werkt.
- Geen bevestiging op tijd: de bewaarde bestanden gaan terug, ufw, netplan, resolved of ssh worden herladen (alleen
  wat veranderd was), `revert.sh` draait, en je krijgt een melding.

Claude kan niet bevestigen: de socket weigert het voor `claude`, en de knop werkt niet vanaf de box zelf en vraagt een
sleutel die alleen in de melding staat.

Tailscale-instellingen (`tailscale set ...`) staan niet in die bestanden: zet de omkering in `revert.sh`.

## Meldingen (ntfy)

Een eigen ntfy-server op `http://homelab.tail4eb878.ts.net:8102`, alleen via het tailnet, iedereen moet inloggen. Op
je telefoon: de ntfy-app → server `http://homelab.tail4eb878.ts.net:8102` toevoegen (precies zo: op een iPhone moet
hij gelijk zijn aan `base-url` van de server) met je gebruiker (het wachtwoord koos je in `19-admin.sh`) →
abonneren op `homelab`. Tailscale moet op je telefoon aan staan. Je krijgt:

- een nieuwe PR op homelab (met een knop naar de PR);
- een bevestigingsvraag, een teruggedraaide of mislukte wijziging;
- een falende health check na een wijziging;
- om 19:00 het dagoverzicht: wat er veranderde (of niets), wat nog niet in de repo staat, en welke kernel- en
  NVIDIA-updates op jou wachten.

Alleen de box kan publiceren (gebruiker `homelab-bot`, token in `/etc/homelab/ntfy-token`, alleen root); jij kunt
alleen lezen. PR-meldingen gebruiken het token van `deploy`, dat daarvoor ook *Pull requests: Read-only* nodig heeft.

## SSH-sleutels via de homelab-pagina

Een nieuw apparaat laten inloggen als `chris` (`SSH_KEY_USER` in `config/admin.conf`), zonder eerst ergens anders in te
loggen: tab **SSH** op `http://homelab.tail4eb878.ts.net:8105/ssh`.

```
pagina (inbox-runner, alleen jouw apparaten) ──sshkey──> homelab-admin (root) ── melding met vingerafdruk ──> telefoon
                                                                    ▲                                         │
                                                                    └─────────── Bevestig (binnen 5 min) ─────┘
                                                                    └─> ~chris/.ssh/authorized_keys (aanvullen)
```

1. Plak de **publieke** sleutel (de inhoud van `~/.ssh/id_ed25519.pub`) en geef hem een naam (het apparaat).
2. `homelab-admin` controleert hem met `ssh-keygen`: precies één sleutel, geen opties (`command=`, `from=`, ...), geen
   privésleutel, RSA minstens 2048 bits. Er gebeurt nog niets met `authorized_keys`.
3. Je krijgt een melding met de naam, de vingerafdruk en het apparaat waarvandaan het kwam. Vergelijk de vingerafdruk
   met `ssh-keygen -lf ~/.ssh/id_ed25519.pub` en druk op **Bevestig** (of via SSH: `sudo homelab-admin confirm key-...`).
4. Pas dan komt de sleutel erbij, met commentaar `<naam> (homelab-pagina <datum>)`; `.ssh` 700, het bestand 600, van
   `chris`. Niet bevestigd binnen `CONFIRM_SECONDS`: de aanvraag vervalt en er verandert niets.

Waarom zo: een sleutel bij `chris` is sudo, dus root. Alleen het account `inbox-runner` (de pagina, die met
`tailscale whois` controleert dat het van jouw apparaten komt) mag een sleutel aanvragen; `claude` en `inbox` worden
geweigerd (en gelogd). Bevestigen kan alleen met de knop, die niet werkt vanaf de box zelf en een sleutel vraagt die
alleen in de melding staat, of met sudo. Claude kan zich dus geen toegang geven, ook niet via de pagina; en een
gestolen laptop op je tailnet kan het niet zonder je telefoon. Hooguit 3 aanvragen tegelijk.

Weghalen doe je zelf in `~chris/.ssh/authorized_keys` (sleutels van de pagina hebben "homelab-pagina" in hun
commentaar). Het bestand zit in de dagelijkse backup (`config/backup.list`). Alles staat in het logboek
(`homelab-admin changes`, soort `sshkey`) en onderaan de tab SSH.

## Inzien

```
homelab-admin changes -n 30    # alles, nieuwste eerst: direct, goedgekeurd, bevestigd, teruggedraaid, geweigerd
homelab-admin status           # wacht er iets op bevestiging, wat mislukte, wat staat nog niet in de repo
```

Het logboek: `/var/log/homelab/changes.jsonl` (één JSON-regel per gebeurtenis).

## Kernel en NVIDIA

`changes/0001` zet kernel- en NVIDIA-pakketten op de blacklist van unattended-upgrades; ook `security-updates` slaat
ze over. Het dagoverzicht meldt welke wachten. Installeer ze zelf (`sudo apt upgrade`, dan `sudo reboot`) en kijk
daarna met `homelab-health` of de GPU er nog is.

## Bewuste afwijking van de brief

De brief vraagt dat Claude niet naar `main` kan pushen of mergen. Claudes GitHub-login kan dat technisch wel (scope
`repo`; zonder GitHub Pro kan een privé-repo `main` niet afschermen). Jouw keuze (2026-10-25): het blijft een
afspraak (CLAUDE.md) plus de pre-push-hook. Een merge naar `main` van homelab betekent root-acties op de box; let bij
het reviewen dus op `changes/` en `scripts/`.

Since 2026-10-30 (your choice): Claude merges its own PRs on the product repos itself (the repos in
`config/repos.conf` except homelab; rules in `claude/CLAUDE.md`). homelab itself stays merge-by-you: a homelab merge
runs scripts as root.
