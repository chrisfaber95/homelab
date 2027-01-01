# homelab: installatie-checklist

Van een lege SSD tot een box waarop Claude Code het overneemt (F-016). Tijdelijk gebouwd op de oude laptop
(7e gen i7, GTX 1050 2 GB) zolang de PSU van de desktop stuk is; daarna gaat de SSD naar de desktop.
Stappen met **(laptop)** zijn alleen voor die tussenfase. Stappen met **(desktop)** pas na de verhuizing.

Versies (Ubuntu 24.04, driver 580) komen uit `research/hardware-and-local-llm.md` en zijn niet opnieuw
gecontroleerd: kijk bij elke stap of er een nieuwere point release is.

## 0. Voorbereiden op de Windows-pc

- [ ] Zet alles wat je wilt houden van de 250 GB SSD ergens anders neer; hij wordt gewist.
- [ ] Controleer dat de SSD in de laptop past (2,5" SATA, of M.2 van hetzelfde type: SATA of NVMe).
- [ ] Download de Ubuntu Server 24.04.x LTS ISO van ubuntu.com.
- [ ] Schrijf de ISO met Rufus naar een USB-stick: partitieschema **GPT**, doelsysteem **UEFI (non CSM)**.
- [ ] Zorg voor een SSH-sleutel: `Test-Path $env:USERPROFILE\.ssh\id_ed25519.pub`, anders `ssh-keygen -t ed25519`.
      Zet de publieke sleutel op GitHub (Settings → SSH and GPG keys), dan kan de installer hem ophalen.
- [ ] Tailscale draait op de Windows-pc en op je telefoon, met MagicDNS aan.
- [ ] Noteer je LAN-subnet (`ipconfig`, bijvoorbeeld `192.168.1.0/24`).

## 1. Laptop klaarmaken **(laptop)**

- [ ] Haal de eigen schijf van de laptop eruit (of koppel hem los), zodat de installer de bootloader niet op de
      verkeerde schijf zet. Plaats de 250 GB SSD.
- [ ] Netwerkkabel erin, lader erin.
- [ ] BIOS/UEFI-setup:
  - [ ] Bootmodus **UEFI**, CSM/Legacy **uit**.
  - [ ] Secure Boot **uit**.
  - [ ] SATA-modus **AHCI** (niet "RAID On" / Intel RST, anders ziet de installer de SSD niet).
  - [ ] Hybride graphics op de standaardinstelling laten.
- [ ] Boot van de USB-stick (meestal F12 of Esc voor het bootmenu).

## 2. Ubuntu Server installeren

- [ ] Taal en toetsenbord naar keuze; type **Ubuntu Server** (niet minimized). "Search for third-party drivers"
      **uit**: de NVIDIA-driver komt in stap 7.
- [ ] Netwerk: de kabel krijgt een adres via DHCP. Geen proxy, standaard mirror.
- [ ] Opslag: **Use an entire disk** → de 250 GB SSD, **Set up this disk as an LVM group** aan,
      **Encrypt with LUKS uit** (de box moet zonder toetsaanslag opstarten).
- [ ] In het overzicht: `ubuntu-lv` → Edit → grootte op het maximum (standaard krijgt hij maar ~100 GB).
- [ ] Profiel: servernaam **`homelab`**, je eigen gebruikersnaam en een wachtwoord (voor `sudo`).
- [ ] Ubuntu Pro overslaan.
- [ ] SSH: **Install OpenSSH server** aan, **Import SSH key → from GitHub** met je GitHub-naam,
      **Allow password authentication over SSH uit**.
- [ ] Featured snaps: niets aanvinken (Docker komt later als rootless Docker, F-018).
- [ ] Na de installatie: USB-stick eruit, reboot.

## 3. Eerste boot: updates en controles

Log in op de laptop zelf of via `ssh <naam>@<lan-ip>` vanaf Windows.

- [ ] `sudo apt update && sudo apt full-upgrade -y && sudo reboot`
- [ ] UEFI-boot: `ls /sys/firmware/efi` bestaat.
- [ ] Fallback-bootloader (de boot-entry van de laptop gaat niet mee naar de desktop):
      `ls /boot/efi/EFI/BOOT/` toont `BOOTX64.EFI`. Zo niet: `sudo dpkg-reconfigure grub-efi-amd64` en kies **Yes**
      bij "Force extra installation to the EFI removable media path".
- [ ] Rootvolume op volle grootte: `df -h /` toont ~230 GB. Zo niet:
      `sudo lvextend -r -l +100%FREE /dev/ubuntu-vg/ubuntu-lv`
- [ ] Tijdzone: `sudo timedatectl set-timezone Europe/Amsterdam`

## 4. Netwerk dat de verhuizing overleeft

Doe dit op het toetsenbord van de laptop, niet via SSH: een fout hier kost je de verbinding.

- [ ] `ls /etc/netplan/` en kijk in het bestand (meestal `50-cloud-init.yaml`): daar staat de interfacenaam
      van de laptop (bijvoorbeeld `enp0s31f6`). Die naam is op de desktop anders.
- [ ] Laat cloud-init netplan niet meer overschrijven:
      `echo 'network: {config: disabled}' | sudo tee /etc/cloud/cloud.cfg.d/99-disable-network-config.cfg`
- [ ] Verplaats het oude bestand: `sudo mv /etc/netplan/50-cloud-init.yaml /root/`
- [ ] Maak `/etc/netplan/01-homelab.yaml` (`sudo nano`):
      ```yaml
      network:
        version: 2
        ethernets:
          wired:
            match:
              name: "en*"
            dhcp4: true
      ```
- [ ] `sudo chmod 600 /etc/netplan/01-homelab.yaml`
- [ ] `sudo netplan try`: werkt het netwerk nog (`ping -c 3 1.1.1.1` in een tweede console, Alt+F2), bevestig met
      Enter; anders draait netplan het na 120 s zelf terug.

## 5. Tailscale en SSH

- [ ] `curl -fsSL https://tailscale.com/install.sh | sh`
- [ ] `sudo tailscale up`: open de URL die hij toont op de Windows-pc en log in.
- [ ] In de Tailscale-admin (Machines → homelab → ...): **Disable key expiry**, anders valt de box na een paar
      maanden van je tailnet en kun je er niet meer bij.
- [ ] SSH alleen met sleutel, ook als cloud-init iets anders heeft neergezet:
      ```bash
      sudo tee /etc/ssh/sshd_config.d/10-homelab.conf <<'EOF'
      PasswordAuthentication no
      KbdInteractiveAuthentication no
      PermitRootLogin no
      EOF
      sudo sshd -t && sudo systemctl restart ssh
      ```
- [ ] Controle: `sudo sshd -T | grep -Ei 'passwordauth|kbdinteractive|permitroot'` toont drie keer `no`.
- [ ] Op Windows in `%USERPROFILE%\.ssh\config`:
      ```
      Host homelab
        HostName homelab
        User <jouwnaam>
      Host homelab-claude
        HostName homelab
        User claude
      ```
- [ ] `ssh homelab` werkt vanaf Windows over Tailscale.

## 6. Firewall

Houd tijdens deze stap een SSH-sessie open en test met een tweede sessie voordat je de eerste sluit.

- [ ] Laat Tailscale ufw niet omzeilen. Standaard zet het een ACCEPT voor alles op `tailscale0` vóór de regels van
      ufw, en dan is elke poort open voor het tailnet:
      `sudo tailscale set --netfilter-mode=nodivert`
- [ ] Vervang het subnet door dat van jou:
      ```bash
      sudo ufw default deny incoming
      sudo ufw default allow outgoing
      sudo ufw allow from 192.168.1.0/24 to any port 22 proto tcp comment 'SSH LAN'
      sudo ufw allow in on tailscale0 to any port 22 proto tcp comment 'SSH tailnet'
      sudo ufw enable
      ```
- [ ] `sudo ufw status verbose` toont alleen poort 22; een tweede `ssh homelab` werkt nog.
- [ ] Test met een tijdelijke dienst (`timeout 60 python3 -m http.server 8099 --bind 0.0.0.0`) dat poort 8099 dicht
      is, zowel op het LAN-adres als op het Tailscale-adres van de box.

## 7. NVIDIA-driver 580

De GTX 1050 is Pascal net als de GTX 1080, dus deze driver blijft na de verhuizing staan.

- [ ] `sudo apt install -y ubuntu-drivers-common`
- [ ] `sudo ubuntu-drivers list --gpgpu`: zoek de `nvidia-driver-580-server`-regel (580 is de laatste tak voor Pascal).
- [ ] `sudo ubuntu-drivers install --gpgpu nvidia:580-server`
- [ ] `sudo apt install -y nvidia-utils-580-server` (voor `nvidia-smi`)
- [ ] `sudo reboot`
- [ ] `nvidia-smi` toont de GTX 1050 met ~2048 MiB en geen processen.

## 8. Geheugen

- [ ] `swapon --show`: is er geen swap, of minder dan 8 GB:
      ```bash
      sudo swapoff -a
      sudo rm -f /swap.img
      sudo fallocate -l 8G /swap.img
      sudo chmod 600 /swap.img
      sudo mkswap /swap.img
      sudo swapon /swap.img
      grep -q '^/swap.img' /etc/fstab || echo '/swap.img none swap sw 0 0' | sudo tee -a /etc/fstab
      ```
- [ ] `echo 'vm.swappiness=10' | sudo tee /etc/sysctl.d/99-homelab.conf && sudo sysctl --system`

## 9. Klep dicht, box blijft aan **(laptop)**

Een apart bestand, zodat je het na de verhuizing in één keer weghaalt.

- [ ] ```bash
      sudo mkdir -p /etc/systemd/logind.conf.d
      sudo tee /etc/systemd/logind.conf.d/laptop-lid.conf <<'EOF'
      [Login]
      HandleLidSwitch=ignore
      HandleLidSwitchExternalPower=ignore
      HandleLidSwitchDocked=ignore
      EOF
      sudo reboot
      ```
- [ ] Klep dicht: `ssh homelab` werkt nog.

## 10. Account voor Claude (zonder sudo)

Claude draait onder een eigen account dat niet in de `sudo`-groep zit; jouw account houdt sudo.

- [ ] ```bash
      sudo useradd -m -s /bin/bash claude
      sudo install -d -m 700 -o claude -g claude /home/claude/.ssh
      sudo install -m 600 -o claude -g claude ~/.ssh/authorized_keys /home/claude/.ssh/authorized_keys
      sudo apt install -y git gh tmux
      ```
- [ ] `sudo -l -U claude` zegt dat `claude` geen sudo mag.
- [ ] `ssh homelab-claude` werkt vanaf Windows.

## 11. Claude Code en GitHub (als `claude`)

- [ ] `ssh homelab-claude`, dan `tmux` (zodat de sessie blijft lopen als SSH wegvalt).
- [ ] `curl -fsSL https://claude.ai/install.sh | bash`, daarna `claude` → `/login`: open de URL op de Windows-pc.
- [ ] `gh auth login` (GitHub.com, HTTPS, login with a web browser: de code invoeren op de pc), dan `gh auth setup-git`.
      Claude pusht naar branches en opent PR's, niet naar `main` (F-018; de pre-push-hook komt in stap 13).
- [ ] `gh repo clone <een privé-repo van jou>` werkt.
- [ ] `git config --global user.name` / `user.email` instellen.

## 12. Eindcontrole op de laptop

- [ ] `ssh homelab` werkt over Tailscale thuis, en vanaf een ander netwerk (bijvoorbeeld de pc op de hotspot van je telefoon).
- [ ] Inloggen met wachtwoord wordt geweigerd:
      `ssh -o PubkeyAuthentication=no -o PreferredAuthentications=password homelab` → `Permission denied (publickey)`.
- [ ] Vanaf het LAN antwoordt alleen poort 22: `Test-NetConnection <lan-ip> -Port 22` is `True`; `sudo ss -tlnp`
      toont geen andere luisterende poorten op het LAN (alles behalve 22 is toch dicht door ufw).
- [ ] `sudo reboot`: de box komt terug zonder toetsaanslag, `ssh homelab` en `nvidia-smi` werken.
- [ ] Als `claude` faalt `sudo -v`.

## 13. Daarna neemt Claude op de box het over

Root-stappen schrijft Claude als script in de repo; jij voert ze uit met je eigen account.

- [ ] De `homelab`-repo op GitHub aanmaken en deze checklist erin zetten.
- [ ] De health check (F-016): driver/GPU, netwerk, schijf, pending reboot; de verwachte GPU en VRAM uit één
      instelling (`EXPECTED_GPU` in `config/health.conf`: GTX 1050 / 2048 MiB nu, GTX 1080 / 8192 MiB na de verhuizing).
      Installeren met je eigen account: `sudo bash /home/claude/homelab/scripts/13-health-check.sh`.
      Daarna `homelab-health`: één regel per check, exit 0 als alles in orde is, 1 bij een FAIL.
- [ ] F-017 (Ollama, `llm`): `sudo bash /home/claude/homelab/scripts/17-llm.sh`. Installeert Ollama (versie en hash
      in `config/llm.conf`), de helper `llm-helper` op poort 8017 (ufw: alleen `tailscale0`) en het model.
      Op de laptop `llama3.1:8b`, bewust grotendeels op de CPU (zie `docs/llm.md`). Controle: `echo test | llm summarize`
      werkt, en vanaf Windows met Tailscale **uit** is `Test-NetConnection <lan-ip> -Port 8017` `False`.
      Zie `docs/llm.md` voor `llm` op Windows.
- [ ] H-012 (LLM router, `llm-route`): installed by the same `17-llm.sh` (service `llm-router` on port 8018, ufw: only
      `tailscale0`; runs as `ROUTER_USER`, where the `claude` CLI must be logged in). Check: `llm-route tiers`,
      `echo test | llm-route ask --caller check --tier easy`, and from Windows with Tailscale **off**
      `Test-NetConnection <lan-ip> -Port 8018` is `False`. Needs the `claude` login of that user for the `hard` tier
      (`echo test | llm-route ask --caller check --tier hard`). See `docs/router.md`.
- [ ] F-018 (projecten, rootless Docker, Node): zie `docs/projects.md`.
  - [ ] Op GitHub een fine-grained token: All repositories, Contents = Read-only.
  - [ ] `sudo bash /home/claude/homelab/scripts/18-projects.sh` (vraagt om het token; controleert dat het niet kan pushen).
  - [ ] Als `claude`: `bash /home/claude/homelab/scripts/18-claude.sh` (rootless Docker en de pre-push-hook).
  - [ ] `homelab-deploy status`: `homelab` en `claude-dashboard` staan er, de dashboard draait.
  - [ ] Dashboard koppelen: `ssh -N -L 18101:127.0.0.1:8101 homelab`, `https://localhost:18101`, apparaat aanmaken;
        daarna `https://homelab:8101` op de telefoon.
  - [ ] Vanaf Windows met Tailscale **uit**: `Test-NetConnection <lan-ip> -Port 8101` is `False`.
  - [ ] VS Code Remote-SSH naar `homelab`, een repo clonen in `~/dev` en `npm ci && npm test` draaien.
- [ ] F-019 (machinewijzigingen door Claude): zie `docs/admin.md`.
  - [ ] Op GitHub het token van `deploy` bewerken: ook *Pull requests: Read-only* (voor de PR-meldingen).
  - [ ] `sudo bash /home/claude/homelab/scripts/19-admin.sh` (de eerste keer; daarna vanuit `/var/lib/homelab/repo`).
        Kies het wachtwoord voor je ntfy-login. Daarna past de box `changes/0001` toe (kernel en NVIDIA niet meer
        via unattended-upgrades).
  - [ ] ntfy-app op de telefoon: server `http://homelab.tail4eb878.ts.net:8102` (de volledige naam), je gebruiker, topic `homelab`; de testmelding komt binnen.
  - [ ] `homelab-admin changes` toont `0001` als toegepast.
  - [ ] Test: een PR die SSH via Tailscale blokkeert mergen, niet bevestigen; binnen 10 minuten werkt SSH weer en
        komt er een melding "teruggedraaid".
- [ ] De externe 2 TB HDD: wacht op het antwoord op de vraag van de lead in F-016.

- [ ] F-020 (bewaking, overzicht, backups): zie `docs/monitor.md`.
  - [ ] `sudo bash /var/lib/homelab/repo/scripts/20-monitor.sh` (maakt meteen een backup en een eerste check).
  - [ ] `http://homelab.tail4eb878.ts.net:8104` op de telefoon toont het overzicht.
  - [ ] Test: een gedeployde dienst stoppen (`sudo systemctl stop homelab-app-claude-dashboard`): binnen 10 minuten
        een melding, en na `start` een melding "weer in orde".
  - [ ] H-023 B8: after the next merge, rerun `scripts/20-monitor.sh`, then do the one-time restore test of the `inbox` dump
        (`docs/monitor.md`, "Restore test checklist") and record date and result in the table there.
  - [ ] Later: de offline-melding (healthchecks.io, `/etc/homelab/heartbeat-url`) en de backups naar de USB-HDD.

- [ ] F-021 (task inbox): zie `docs/inbox.md`.
  - [ ] `claude setup-token` (op Windows of als `claude` op de box) voor een token van Claude Code.
  - [ ] Op GitHub een fine-grained token voor de inbox: All repositories, Contents, Pull requests and Workflows: Read and write; Checks, Commit statuses and Actions: Read-only (the inbox reads CI before it merges a build without me; without Workflows it cannot push a task that adds a `.github/workflows/` file).
  - [ ] `sudo bash /var/lib/homelab/repo/scripts/21-inbox.sh` (vraagt om beide tokens).
  - [ ] `http://homelab.tail4eb878.ts.net:8105` op de telefoon: een vraag-taak geeft een antwoord, een code-taak een PR.
- [ ] H-021 (frontend): `scripts/21-inbox.sh` bouwt `frontend/dist` als wegwerpgebruiker (geen npm als root) en controleert `/usr/local/lib/homelab/frontend/dist/index.html`. Na de merge `scripts/21-inbox.sh` opnieuw draaien (de rerun-regel doet dat); controleer met `ls -l /usr/local/lib/homelab/frontend/dist`.
  - [ ] Verify on the box: `ls -l /usr/local/lib/homelab/frontend/dist` shows a non-empty `index.html` (built by the throwaway user, owned by root), `systemctl is-active homelab-inbox` is `active`, and the inbox looks unchanged on the phone (homelab page, `/taken`, `/search`, a task page): `PORTED_PAGES` is empty, so every page is still rendered by Python. `curl -s http://homelab.tail4eb878.ts.net:8105/api/session` returns a `csrf_token`. Docs: `docs/dashboard.md`.
- [ ] F-022 (jobs en skills): zie `docs/jobs.md`. Zit in de inbox: na de merge `scripts/21-inbox.sh` opnieuw draaien.
  - [ ] Als `claude`: `bash /var/lib/homelab/repo/scripts/18-claude.sh` opnieuw (de pre-push-hook houdt ook `jobs` tegen).
  - [ ] Op de pagina, tab Jobs: een job in woorden opstellen, bevestigen; hij staat op de branch `jobs` en "Nu draaien"
        geeft een resultaat in de geschiedenis.
- [ ] Jobs en geheugen in een privé repo (zodat `homelab` public kan):
  - [ ] `gh repo create chrisfaber95/homelab-data --private` (op Windows of als `claude`).
  - [ ] `sudo bash /var/lib/homelab/repo/scripts/21-inbox.sh`: controleert dat de repo privé is en dat het token
        erin kan schrijven.
  - [ ] Op de pagina een job of voorkeur opslaan: hij staat in `homelab-data`, niet in `homelab`.
- [ ] Skills voor `claude` (`config/claude.conf`): frontend-design, web-artifacts-builder, webapp-testing.
  - [ ] `homelab-admin status`: de pakketten uit `config/machine.conf` staan er (anders legt `homelab-admin` ze aan).
  - [ ] Als `claude`: `bash /var/lib/homelab/repo/scripts/18-claude.sh` opnieuw; eindigt met "Klaar" (de Chromium-test
        zit erin).
- [ ] Agents en plugins voor `claude` (`config/claude.conf`, `claude/agents/`): change-reviewer, rebuild-auditor,
      exposure-checker, health-triage; plugins pr-review-toolkit, claude-md-management.
  - [ ] Als `claude`: `bash /var/lib/homelab/repo/scripts/18-claude.sh` opnieuw; eindigt met "Klaar".
  - [ ] In een nieuwe sessie van `claude`: `/agents` toont de vier eigen agents en die van pr-review-toolkit.
  - [ ] `claude plugin list`: de twee plugins staan aan, `@homelab-pinned`.
- [ ] F-023 (geheugen): zie `docs/memory.md`. Zit in de inbox: na de merge `scripts/21-inbox.sh` opnieuw draaien.
  - [ ] Als `claude`: `bash /var/lib/homelab/repo/scripts/18-claude.sh` opnieuw (de pre-push-hook houdt ook `memory` tegen).
  - [ ] Op de pagina, tab Geheugen: zelf een voorkeur toevoegen; hij staat op de branch `memory`, met jou als auteur.
  - [ ] Een PR van de inbox corrigeren in een commentaar ("geen emoji in commit-berichten"): na de nieuwe ronde staat
        er een voorkeur met een link naar dat commentaar, en een volgende taak hoeft die correctie niet meer.
  - [ ] Een vraag-taak "wanneer faalde ... het laatst?" antwoordt met de datum en de link van de eerdere taak.
- [ ] Automatisch doorsturen (repo "auto" in de inbox): zie `docs/inbox.md`. Na de merge `scripts/21-inbox.sh` opnieuw draaien
      (nieuwe `inbox-task`-actie `route`).
  - [ ] Op `/taken`: repo "auto", bericht "fix de login in visualshopping-server en pas de client aan". Er verschijnen
        twee taken onder het bericht, de tweede start pas na de eerste, en na afloop komt er een samenvatting.
  - [ ] Een vaag bericht geeft één vraag terug; annuleren van het bericht stopt de taken die nog liepen.
- [ ] F-024 (homelab-pagina): zie `docs/dashboard.md`. Na de merge, in deze volgorde:
  - [ ] `sudo bash /var/lib/homelab/repo/scripts/17-llm.sh` (de helper krijgt `/usage/hourly`).
  - [ ] `sudo bash /var/lib/homelab/repo/scripts/20-monitor.sh` (8104 verwijst naar de nieuwe pagina).
  - [ ] `sudo bash /var/lib/homelab/repo/scripts/21-inbox.sh` (de runners, accounts en taakscript; de pagina zelf is de Java-jar, `scripts/27-backend.sh`).
  - [ ] Op de telefoon en op de pc: `http://homelab.tail4eb878.ts.net:8105` toont de statuszin, nu bezig, de
        tijdlijn, deze week en gezondheid; niet zijwaarts scrollen. `:8104` verwijst ernaar.
  - [ ] Een job "Nu draaien": hij staat binnen een paar seconden onder Nu bezig, het log loopt mee, en na afloop
        verdwijnt hij en staat hij als merkje op de tijdlijn. Een lopende run annuleren werkt.
  - [ ] Vanaf het LAN zonder Tailscale (`http://192.168.1.102:8105`) wordt de pagina geweigerd.
  - [x] De vormgeving goedkeuren (`user_check` van de brief): goedgekeurd op 2026-10-26, in een preview op de box.

- [ ] SSH-sleutels via de homelab-pagina: zie `docs/admin.md`. Na de merge, in deze volgorde:
  - [ ] `sudo bash /var/lib/homelab/repo/scripts/19-admin.sh` (de actie `sshkey` en `SSH_KEY_USER`).
  - [ ] `sudo bash /var/lib/homelab/repo/scripts/21-inbox.sh` (de tab SSH).
  - [ ] Op een ander apparaat: `ssh-keygen -t ed25519 -f ~/.ssh/homelab-test`, de inhoud van `homelab-test.pub`
        op de tab SSH plakken met naam `test`. Melding met dezelfde vingerafdruk als `ssh-keygen -lf ~/.ssh/homelab-test.pub`.
  - [ ] Bevestig: `ssh -i ~/.ssh/homelab-test chris@homelab` werkt; de tab SSH toont "toegevoegd".
  - [ ] Nog een aanvraag en niet bevestigen: na 5 minuten "niet bevestigd", en niets in `authorized_keys`.
  - [ ] Als `claude`: een `sshkey`-verzoek op de socket wordt geweigerd (staat als `refused` in `homelab-admin changes`).
  - [ ] De testsleutel weer weghalen uit `~/.ssh/authorized_keys`.
- [ ] H-001 briefs (tab Briefs, planner, brief reviewer, handoff): see `docs/briefs.md`. After the merge:
  - [ ] `sudo bash /var/lib/homelab/repo/scripts/21-inbox.sh` (new `inbox-task` action `review`, tab Briefs).
  - [ ] `/briefs` lists the approved briefs from `chrisfaber95/product`; a draft has no Build button.
  - [ ] Design a small brief in `~/dev/product`, merge its PR, press Build: the planner's tasks appear under the
        build, a task with `after` waits for its predecessor's merge.
  - [ ] Every task PR gets a brief-review comment; a ❌ sends it back once before the notification.
  - [ ] After the last merge a `handoff/<id>` PR in the product repo sets `status: handed-off`.
- [ ] Install scripts run themselves after a merge (`docs/admin.md`, "Install scripts after a merge"). After the
      merge, in this order:
  - [x] `sudo bash /var/lib/homelab/repo/scripts/19-admin.sh` (the new `homelab-admin`; it remembers every script
        as already run). Done 2026-10-30.
  - [x] Claude runs `bash /var/lib/homelab/repo/scripts/18-claude.sh` once (no sudo), so the new
        `~/.claude/CLAUDE.md` with "Merging product PRs" is installed. Done 2026-10-30.
  - [x] A small PR that only changes a comment in `config/health.conf`: within a minute of the merge a notification
        "13-health-check.sh ran", and `homelab-admin changes` shows `script  script-13-health-check`. PR #43: ran
        3 s after the merge. `20-monitor.sh` (also watches the file) then killed `homelab-admin` mid-run; fixed in #44.
  - [x] A PR that changes `bin/homelab-admin` (#44): `20-monitor.sh` and `21-inbox.sh` ran and `homelab-admin`
        restarted itself with the new version; the overview page stayed up.
  - [ ] The next PR that changes `bin/homelab-admin`: no "Run 19-admin.sh yourself" notification any more (#45).
  - [ ] Claude merges one of its own product PRs (e.g. claude-dashboard) and `homelab-deploy status` shows the new
        commit.
- [ ] Briefs: approve on the page and build without me (`docs/briefs.md`). After the merge (`21-inbox.sh` runs by
      itself) and the merge of the product repo PR (designer merges drafts itself):
  - [ ] Design a small brief in `~/dev/product`: the designer merges it as `draft`; it appears under **To approve**.
  - [ ] **Park** a test draft: `status: parked` on main of the product repo, gone from the page.
  - [ ] **Approve & build without me** on a brief for one product repo: a commit "approved on the homelab page by
        ..." on main, the build page shows **Build without me** with the Stop button.
  - [ ] A task PR with all ✅ and green CI is merged by the inbox, with a notification; the handoff PR is merged too.
  - [ ] A task PR with a ❌ after the rework round gets the usual notification "... waits for you" and stays open.
- [ ] claude-dashboard: approve and deny permission prompts from the dashboard (F-005; was team-hq T-045, moved
      2026-10-30). Use a phone or tablet that is paired with `https://homelab:8101` (`docs/projects.md`); the box itself
      counts as "this PC" and is refused. A scratch project in `~/dev` of `claude`, harmless command only. Until all
      four pass, use approve/deny only for your own testing; F-005 isn't shipped before that.
  - [ ] Allow: a dashboard-launched session asks to `touch proof-file.txt`; Approve on the phone, then the file
        exists and the session continues.
  - [ ] Deny: the same request; Deny, then there is no file and the session continues and says it was denied.
  - [ ] Expiry: an unanswered request falls back to the normal prompt (`claude attach`) and shows as expired.
  - [ ] Each of the three is in the approval log (`/home/claude/.local/share/claude-dashboard/commands.log`) with
        time, device, session and command. Anything that fails: a task in the inbox (repo `claude-dashboard`).
- [ ] `claude` voor chris (stond niet in zijn PATH: Claude Code is per gebruiker geïnstalleerd en chris had geen eigen installatie). Als chris: `bash /var/lib/homelab/repo/scripts/22-claude-chris.sh`; log opnieuw in (SSH) en controleer `which claude` en `claude --version`, daarna `claude` → `/login`.

## 13b. Home Assistant (H-008)

- [ ] After the merge, root runs `scripts/18-projects.sh` (creates `/srv/homelab/data/homeassistant`); within a minute
      `homelab-deploy status` shows `homeassistant` running. If it started before Tailscale was up, it retries itself.
- [ ] `bin/homelab-exposure` passes on the box (port 8110 only on `100.85.70.34`, LAN address refuses).
- [ ] `http://homelab:8110` opens over Tailscale (phone app too) and not from the LAN (`http://<box LAN ip>:8110`).
- [ ] Create the owner account, a scene and an automation; `homelab-admin service restart` is not needed: reboot the
      box and check they are still there. `/srv/homelab/data/homeassistant/config` is in the next backup.
- [ ] HACS (H-008): `scripts/23-hacs.sh` runs after the merge (config/hacs.pins). Restart Home Assistant once, add HACS
      and log in to GitHub with your own account (`docs/projects.md`, "HACS and pinned custom integrations").

## 14. Verhuizen naar de desktop **(desktop)**

- [ ] Nieuwe PSU erin. BIOS/UEFI van de desktop:
  - [ ] Bootmodus **UEFI**, CSM **uit**, Secure Boot **uit**.
  - [ ] SATA-modus **AHCI**.
  - [ ] **Restore on AC power loss** → Power On.
- [ ] Laptop uit, SSD naar de desktop, netwerkkabel erin, opstarten (zonder monitor als het kan).
- [ ] `ssh homelab` werkt over Tailscale. Lukt het niet: monitor erop en kijk met `ip a` of de kabelinterface een adres heeft.
- [ ] `nvidia-smi` toont de GTX 1080 met ~8192 MiB en geen processen.
- [ ] `sudo rm /etc/systemd/logind.conf.d/laptop-lid.conf`
- [ ] In `config/health.conf`: `EXPECTED_GPU="NVIDIA GeForce GTX 1080, 8192 MiB"` (commit en push), dan
      `sudo bash /home/claude/homelab/scripts/13-health-check.sh`; `homelab-health` slaagt.
- [ ] `sudo reboot`, en daarna stekker eruit en er weer in: de box komt beide keren terug, de health check slaagt en
      `homelab-deploy status` toont alle diensten draaiend.
- [ ] F-017: in `config/llm.conf` `LLM_NUM_CTX=8192` (het model `llama3.1:8b` blijft; commit en push), dan
      `sudo bash /home/claude/homelab/scripts/17-llm.sh`; `ollama ps` en `llm usage` tonen 100% GPU.

## H-015: forge

- [ ] After the merge, root runs `18-projects.sh` (and `25-forge.sh`). Then, once, by hand as the forge account: install the Claude CLI, `claude` login and `gh auth login` (docs/projects.md, forge). `homelab-deploy status` shows forge; the homelab page shows a Forge block that says Stopped; Start runs it, Stop ends it, and `sudo systemctl restart homelab-app-forge` (via homelab-admin) brings it back Stopped. From Windows with Tailscale off `Test-NetConnection <lan-ip> -Port 8120` is `False`.

- [ ] sdlc-studio on PostgreSQL (HL-21): `18-projects.sh` runs `34-sdlc-studio.sh` (account, role and database) before the unit. `http://homelab:8111` shows the same projects as before.
- [ ] forge and its login: after the merge of the gitleaks PR, `homelab-health` shows `forge` without a fault and `sudo ls /var/lib/forge-github` shows `hosts.yml` (docs/projects.md, forge).
- [ ] ashfall-world (forge's world): after the merge `homelab-admin` runs `18-projects.sh` (Rust for deploy, `27-ashfall.sh` for the account and database, the unit). Did that run fail (say rustup could not download), it is not retried by itself: `sudo bash /var/lib/homelab/repo/scripts/18-projects.sh`. Within a few minutes (the first cargo build compiles every dependency) `homelab-deploy status` shows ashfall-world ok; `systemctl is-enabled homelab-app-ashfall-world` says enabled. `http://homelab:8123` opens over Tailscale and shows the map, the date and the chronicle, and the tick goes up. `ss -ltn` shows 8123 only on 100.85.70.34; from Windows with Tailscale off `Test-NetConnection <lan-ip> -Port 8123` is `False`. `bin/homelab-exposure` passes. The next merge forge makes on ashfall-world shows up by itself.

## H-018: kitt

- [ ] After the merge, `homelab-admin` runs `18-projects.sh` (the unit) and `21-inbox.sh` (the gate and the door). `homelab-deploy status` shows kitt; `systemctl is-enabled homelab-app-kitt` says enabled (it also starts again after a reboot). `http://homelab:8121` opens from your phone (since H-033 it is `https://homelab.tail4eb878.ts.net:8121`, see below) and shows Kitt under Services on the homelab page. From the LAN address (`curl http://<lan-ip>:8121/`) there is no answer, and from a device of another tailnet user (or from the box: `curl http://100.85.70.34:8121/`) a 403. `bin/homelab-exposure` passes. Take `approve` out of kitt in `config/clients.json`: the bell lists, its buttons say approvals are off. Switch Kitt off on the homelab page: the app shows it is disconnected. `docs/kitt.md`.

- [ ] H-033 kitt over HTTPS: switch on "HTTPS Certificates" for the tailnet (Tailscale admin console, DNS; `tailscale status --json | jq .CertDomains` not `null`). After the merge `changes/0015-kitt-https` runs `scripts/32-kitt-cert.sh` (certificate in `/var/lib/homelab-kitt-cert`, `homelab-kitt-cert.timer` enabled); if it failed on that switch, run `sudo bash /var/lib/homelab/repo/scripts/32-kitt-cert.sh` after switching it on. The backend restarts with the new jar; `https://homelab.tail4eb878.ts.net:8121` opens from your phone (the link under Services on the homelab page); `curl http://100.85.70.34:8121/` gets no answer; `systemctl list-timers homelab-kitt-cert.timer` shows the next run; `bin/homelab-exposure` passes. `docs/kitt.md`, "HTTPS".

## H-012: search index (index side)

- [ ] After the merge: `sudo bash /var/lib/homelab/repo/scripts/21-inbox.sh` (copies the inbox transcripts to
      `/var/lib/inbox-sessions/projects`), then `sudo bash /var/lib/homelab/repo/scripts/24-search.sh`. As `claude`,
      first `gh repo clone chrisfaber95/homelab-data ~/dev/homelab-data` if it is not there (memory source).
- [ ] `homelab-search status` shows chunks for every source; `systemctl list-timers homelab-search-sync.timer` shows
      03:15; the day after, `journalctl -u homelab-search-sync` shows only changed files.
- [ ] After the move to the GTX 1080: measure GPU memory and fill in the table in `docs/search.md`.
- [ ] H-012 query side: re-run `sudo bash /var/lib/homelab/repo/scripts/24-search.sh` (service `homelab-search-api` on
      port 8019, ufw only `tailscale0`, MCP tool registered for `claude`), then as `claude`
      `bash /home/claude/homelab/scripts/18-claude.sh` for the session instruction. Check: `homelab-search query "router tiers"`,
      `homelab-search ask "where is the router config?"` (answer with `[1]` links and a request id), a nonsense question
      says nothing relevant was found, `claude mcp list` shows `homelab-search`, and from Windows with Tailscale **off**
      `Test-NetConnection <lan-ip> -Port 8019` is `False`. Tune `query.min_score` in `config/search.json` (docs/search.md).
- [ ] H-012 Search tab: after the merge root re-runs `21-inbox.sh`. On the phone (Tailscale on) open
      `http://homelab.tail4eb878.ts.net:8105/search`: ask a question, tick **Hard question** once, filter on a project,
      tap a citation, tap **Bad answer** and see it under caller `search` in `llm-route usage`. `bin/homelab-exposure`
      passes on the box (now with the router, search API and page); `Test-NetConnection <lan-ip> -Port 8105` is `False`.
- [ ] H-016 conversation: after the merge root re-runs `21-inbox.sh` (installs `config/clients.json`). Open a task from
      the page and see it, its question and the notification in the table `conversation` of the PostgreSQL database `inbox`;
      restart `homelab-inbox` and the rows are still there. A client token (`/etc/homelab/chat-<client>-token`) is only
      needed once the Discord bot exists; test the door with `curl -H "Authorization: Bearer <token>" 'http://127.0.0.1:8105/api/chat/entries?after=0'`.
- [ ] H-016 Discord bot: create the Discord application and enter the token once (`docs/discord.md`), then
      `sudo bash /var/lib/homelab/repo/scripts/26-discord-bot.sh` (also run by `21-inbox.sh` on every rebuild; account `discord-bot`, own venv with hashed
      discord.py, unit `homelab-discord-bot`, no port). Check: in the DM a plain question gets a cited answer with a
      **Make this a task** button; `!status` works; a message from another account or a server channel does nothing (see the
      journal); `!drafts` buttons ask for a Confirm; with approvals off on the homelab page they say so.
      `bin/homelab-exposure` still passes and nothing new listens.

## H-023: inbox database (B2)

- [ ] After the merge `homelab-admin` runs `28-inbox-db.sh` (or: `sudo bash /var/lib/homelab/repo/scripts/28-inbox-db.sh`). It ends with
      "inbox database ready" (round trip as `inbox-runner` → `inbox_app` over the socket). `ss -ltnp | grep -i postgres` prints nothing;
      `sudo -u postgres psql -c 'show listen_addresses'` is empty; forge and ashfall still work. Docs: `docs/inbox-db.md`.

## H-024: overview, live and log reads in Java (M1)

- [ ] After the merge `homelab-admin` runs `21-inbox.sh` and then `27-backend.sh` (a few minutes in between where the Overview shows an error;
      see `docs/inbox-backend.md`). Then open the homelab page on the phone: the Overview, "Running now" (formerly "Nu bezig") and a task's live log work as before;
      `python3 backend/parity/parity.py --only /api/overview --only /api/live --only /api/log --java-secret-file /var/lib/homelab-inbox/backend-secret`
      (from a tailnet device or with a tunnel, see "Parity runs") prints no `DIFF` (a `started` difference on a task in its second round is known).
      Rollback: revert the PR, no re-import needed.

## H-024: skills and memory reads in Java (M2)

- [ ] After the merge `homelab-admin` runs `21-inbox.sh` and then `27-backend.sh` (a few minutes in between where the Skills and Memory pages show an
      error; see `docs/inbox-backend.md`). Then on the phone: the Skills tab (skills, jobs per skill, proposals), the Memory tab (list, search, one
      entry) look as before, and adding, editing and deleting an entry still works (writes stay in Python).
      `python3 backend/parity/parity.py --only /api/skills --only /api/memory --java-secret-file /var/lib/homelab-inbox/backend-secret`
      (from a tailnet device or with a tunnel, see "Parity runs") prints no `DIFF`. Rollback: revert the PR, no re-import needed.

## H-023: inbox backend (B3)

- [ ] After the merge `homelab-admin` runs `27-backend.sh` (or: `sudo bash /var/lib/homelab/repo/scripts/27-backend.sh`; it needs
      `28-inbox-db.sh` first). It installs OpenJDK 21, builds `backend/` as a throwaway user and ends with "inbox backend ready" and a heap
      snapshot. `curl http://127.0.0.1:8130/api/backend/health` answers `{"status":"ok",...}`; `ss -ltnp | grep 8130` shows
      `127.0.0.1` only; `systemctl is-active homelab-inbox-backend` is `active`; `bin/homelab-exposure` passes (backend lines OK);
      the old inbox on 8105 still works. Then measure the heap (`docs/inbox-backend.md`, "Measuring the heap on the box") and fill in the
      **Measured values** table there (a PR, or tell Claude the numbers).

- [ ] H-024 M4 conversation store (Java is the only writer): after the merge `scripts/conversation-import.sh` (called by `21-inbox.sh` and `27-backend.sh`, whichever runs last) imports `conversation`, `conversation_refusals` and
      the `switch:*` keys once (`import-conversation --if-not-imported`). Send the Discord bot a message and read it back, open kitt on the
      phone and see the same thread, toggle the Discord switch on the homelab page. Rollback: `docs/inbox-backend.md`, "Conversation store (M4)".

- [ ] H-024 M5 memory writes (Java is the only writer of `memory-repo`): after the merge `scripts/memory-import.sh` (called by `21-inbox.sh` and `27-backend.sh`) runs `import-memory --if-not-imported`. Check `memory-repo/.git/inbox-memory-owner`, add, edit and delete an entry on the Memory page and see the commits on GitHub, finish a task and see its history entry. The backend unit lost `IPAddressDeny=any` (it pushes to GitHub). Rollback: `docs/inbox-backend.md`, "Memory writes (M5)".
- [ ] H-024 M6 job files (Java is the only writer of `jobs-repo`): after the merge `scripts/jobs-import.sh` (called by `21-inbox.sh` and `27-backend.sh`) runs `import-jobs --if-not-imported`. Check `jobs-repo/.git/inbox-jobs-owner`, pause, resume, change and delete a job on the Jobs page and pause one from kitt, and see the commits on the `jobs` branch. The backend unit's `ReadWritePaths` now has `jobs-repo` too. Rollback: `docs/inbox-backend.md`, "Job files (M6)".

- [ ] H-028 X2 clean-up: the Python inbox is removed (`bin/homelab_inbox/`, `web/`, `homelab-inbox.service`, the import scripts). After the merge `21-inbox.sh` reruns (rerun line changed), removes the old unit and checks `/api/backend/health` on 8105 (200). Check the phone page on 8105 and that a Discord message gets an answer.

## H-033: voice service

- [ ] A new script only gets a baseline from `homelab-admin`, so run it by hand once: `sudo bash /var/lib/homelab/repo/scripts/31-voice.sh`
      (needs the network for PyPI and huggingface.co; about 1 GB of downloads). It ends with "voice service ready on 127.0.0.1:8132" and
      "sample ok" for each of the 4 voices. Check: `ss -ltn | grep 8132` shows `127.0.0.1` only, `bin/homelab-exposure` passes (voice lines OK),
      `curl -s http://127.0.0.1:8132/v1/voices` lists 4 voices, and `find / -xdev \( -name '*.webm' -o -name '*.wav' \) -mmin -5 2>/dev/null`
      lists no recording of a turn after you have made some. Docs: `docs/voice.md`.
- [ ] H-035 Dutch voices: `31-voice.sh` runs again after the merge (it lists `config/voice.json`) and downloads `nl_NL-pim-medium` and `nl_NL-ronnie-medium`
      (about 125 MB, sha256 checked); its output then shows "sample ok" for 6 voices. If it did not run, run it by hand. Open the Kitt voice section: English
      and Dutch each have a choice, Alan and Pim are selected. Only you can judge how Pim sounds; Ronnie is the other candidate.
- [ ] H-035 deploy check: `homelab-voice-check` has a fourth call, `event-stream`. After the merge run `sudo bash /var/lib/homelab/repo/scripts/33-voice-check.sh`
      (it re-runs by itself, because `bin/homelab-voice-check` is in its rerun line) and look for `PASS event-stream` in `sudo homelab-voice-check`.
- [ ] H-034 voice check: run `sudo bash /var/lib/homelab/repo/scripts/33-voice-check.sh` once by hand (a new script only gets a baseline from `homelab-admin`). It installs `homelab-voice-check` and `homelab-voice-check.path`; after every homelab deploy the check runs and `homelab-health | grep voice` shows its result. It fails until the voice fixes of H-034 are in. `docs/voice.md`, "Deployed check".
- [ ] H-037 Kokoro-82M: `31-voice.sh` runs again after the merge (`voice/`, `config/voice.json`, the unit changed) and installs `kokoro-onnx` and downloads
      `kokoro-v1.0.onnx` and `voices-v1.0.bin` into `/var/lib/homelab-voice/kokoro` (about 350 MB, sha256 checked); its output shows "sample ok" for the
      `kokoro-*` voices. If it did not run, run it by hand. `sudo homelab-voice-check` shows `PASS kokoro`. Open the Kitt voice section: six Kokoro
      voices are listed under English and their samples play. Piper Alan is still the English default (`VOICE_DEFAULT_EN` in `config/inbox.conf`). Only you can
      judge how Kokoro sounds: listen, and change that one line only if you prefer it and the PR's warm median gap is at most 1 s. `docs/voice.md`.
