#!/usr/bin/env bash
# homelab: F-021, de task inbox.
# - Account inbox: hier draaien de taken (Claude in auto mode). Geen GitHub-toegang, geen toegang tot /home/claude.
# - Account inbox-runner: de pagina en de wachtrij (sinds H-028 de Java-dienst homelab-inbox-backend, scripts/27-backend.sh); pusht inbox/<id>-branches en opent PR's met
#   een eigen token, en mag precies één opdracht als inbox draaien (homelab-inbox-task, via sudo).
# - Drie tokens: Claude Code voor inbox (claude setup-token), GitHub voor inbox-runner, ntfy voor inbox-runner.
# - Jobs en skills (F-022) zitten in dezelfde dienst; jobs en geheugen (F-023) staan op de branches jobs en memory
#   van DATA_REPO, een eigen privé repo (de homelab-repo mag public).
# Opnieuw draaien na een wijziging aan bin/homelab-inbox-task, runner/, bin/homelab-admin, bin/homelab-health, frontend/ of config/inbox.conf.
# Draai als: sudo bash /var/lib/homelab/repo/scripts/21-inbox.sh
# homelab-rerun: root runner bin/homelab-inbox-task bin/homelab-kitt-assist bin/homelab-kitt-work bin/homelab-kitt-gh bin/homelab-kitt-idea bin/homelab-kitt-session bin/homelab-kitt-door bin/homelab-admin bin/homelab-health python scripts/lib/shared-python.sh frontend config/inbox.conf config/services.conf config/clients.json config/idea-context.json config/admin.conf config/deploy.conf config/llm.conf config/backup.conf
set -euo pipefail

REPO="$(dirname "$(dirname "$(readlink -f "$0")")")"
DEST=/usr/local/lib/homelab

if [[ $EUID -ne 0 ]]; then
  echo "Draai met sudo." >&2
  exit 1
fi
for f in deploy admin inbox; do
  # shellcheck disable=SC1090
  source "$REPO/config/$f.conf"
done

echo "== Pakketten (jobs, F-022: YAML-koppen en het kopiëren van skills)"
dpkg -s python3-yaml rsync >/dev/null 2>&1 || apt-get install -y -qq python3-yaml rsync

echo "== Accounts en mappen"
getent group inbox-share >/dev/null || groupadd -r inbox-share
id inbox >/dev/null 2>&1 || useradd -r -m -d "$TASK_HOME" -s /bin/bash -U inbox
id inbox-runner >/dev/null 2>&1 || useradd -r -m -d "$RUNNER_HOME" -s /usr/sbin/nologin -U inbox-runner
usermod -a -G inbox-share inbox
usermod -a -G inbox-share inbox-runner
install -d -m 2750 -o inbox-runner -g inbox-share "$RUNNER_HOME" "$RUNNER_HOME/repos" "$RUNNER_HOME/share"
install -d -m 2750 -o inbox -g inbox-share "$TASK_HOME" "$TASK_HOME/out"
install -d -m 700 -o inbox -g inbox "$TASK_HOME/work"

echo "== The backend may write kitt's conversation notes into the second brain's inbox (H-037)"
# The backend (inbox-runner) writes one new note per ended conversation in $SECOND_BRAIN_INBOX (raw/inbox of the vault,
# drwxrwsr-x claude:obsidian) and nothing else in the vault: that rule is in ConversationSummaries, the group gives write
# access to the whole vault. Only inbox-runner joins, never the task account inbox. The running backend sees the group
# after its next restart (scripts/27-backend.sh); notes kept on the box until then are written at that start.
# No vault yet (a rebuild before the vault is back): skipped; the summaries stay on the box and go out after a rerun.
if getent group obsidian >/dev/null && [[ -d "$SECOND_BRAIN_INBOX" ]]; then
  id -nG inbox-runner | tr ' ' '\n' | grep -qx obsidian || usermod -a -G obsidian inbox-runner
  runuser -u inbox-runner -- test -w "$SECOND_BRAIN_INBOX" \
    || { echo "inbox-runner cannot write in $SECOND_BRAIN_INBOX (group obsidian, mode 2775 expected)." >&2; exit 1; }
  if id -nG inbox | tr ' ' '\n' | grep -qx obsidian; then echo "inbox must not be in group obsidian." >&2; exit 1; fi
else
  echo "WARNING: no group obsidian or no $SECOND_BRAIN_INBOX: kitt's notes stay on the box for now." >&2
fi

echo "== claude-dashboard may list inbox sessions (read-only)"
# The dashboard runs as claude and lists the live sessions in $SESSIONS_COPY/sessions (CLAUDE_EXTRA_DIRS in
# deploy/claude-dashboard.service). An ACL on $TASK_HOME/.claude/sessions doesn't last: Claude Code chmods that folder
# to 0700 on every start, which zeroes the ACL mask. So inbox copies the *.json files (never the .key files) into a
# folder of group claude, on every change and once a minute. The copies are 0640 and new files take the group of the
# setgid folder; rsync gets no -p, so it never touches the folder's own mode.
SESSIONS_COPY=/var/lib/inbox-sessions
dpkg -s acl >/dev/null 2>&1 || apt-get install -y -qq acl
for d in "$TASK_HOME/.claude" "$TASK_HOME/.claude/sessions"; do
  [[ -d $d ]] || install -d -m 700 -o inbox -g inbox "$d"
done
# H-012: the search index reads the inbox transcripts (projects/*/*.jsonl) from the same copy. Text only; the indexer
# scrubs secrets from every chunk, and the copy is as private as the session files (group claude, 0640).
install -d -m 2750 -o inbox -g claude "$SESSIONS_COPY" "$SESSIONS_COPY/sessions" "$SESSIONS_COPY/projects"
# The ACLs of the first attempt (homelab#49): claude no longer needs to pass through $TASK_HOME.
for p in "$TASK_HOME" "$TASK_HOME/.claude" "$TASK_HOME/.claude/sessions" "$TASK_HOME"/.claude/sessions/*.json; do
  [[ -e $p ]] || continue
  if getfacl -cp "$p" 2>/dev/null | grep -q '^user:claude:'; then setfacl -x u:claude "$p"; fi
done
setfacl -k "$TASK_HOME/.claude/sessions"
cat > /etc/systemd/system/homelab-inbox-sessions.service <<EOF
[Unit]
Description=homelab: copy the inbox session files for claude-dashboard (read-only)

[Service]
Type=oneshot
User=inbox
Group=inbox
UMask=0027
ExecStart=/usr/bin/rsync -rt --delete --chmod=F640 --include=*.json --exclude=* $TASK_HOME/.claude/sessions/ $SESSIONS_COPY/sessions/
ExecStart=/usr/bin/rsync -rt --delete --prune-empty-dirs --chmod=D2750,F640 --include=*/ --include=*.jsonl --exclude=* $TASK_HOME/.claude/projects/ $SESSIONS_COPY/projects/
EOF
cat > /etc/systemd/system/homelab-inbox-sessions.path <<EOF
[Unit]
Description=homelab: copy the inbox session files when they change

[Path]
PathChanged=$TASK_HOME/.claude/sessions
Unit=homelab-inbox-sessions.service

[Install]
WantedBy=multi-user.target
EOF
# A safety net for missed events: status changes of a long task still show within a minute.
cat > /etc/systemd/system/homelab-inbox-sessions.timer <<EOF
[Unit]
Description=homelab: copy the inbox session files once a minute

[Timer]
OnBootSec=1min
OnUnitActiveSec=1min

[Install]
WantedBy=timers.target
EOF
systemctl daemon-reload
systemctl enable --now homelab-inbox-sessions.path homelab-inbox-sessions.timer
systemctl start homelab-inbox-sessions.service
runuser -u claude -- ls "$SESSIONS_COPY/sessions" >/dev/null
for f in "$SESSIONS_COPY"/sessions/*; do
  [[ -e $f ]] || continue
  runuser -u claude -- test -r "$f" || { echo "claude can't read $f." >&2; exit 1; }
done
if runuser -u claude -- ls "$TASK_HOME/.claude" >/dev/null 2>&1; then
  echo "claude can still reach $TASK_HOME/.claude." >&2
  exit 1
fi

echo "== Claude Code voor inbox"
if [[ ! -x "$TASK_HOME/.local/bin/claude" ]]; then
  (cd / && sudo -u inbox -H bash -c 'curl -fsSL https://claude.ai/install.sh | bash')
fi
"$TASK_HOME/.local/bin/claude" --version

echo "== Programma's naar $DEST"
install -d -m 755 "$DEST/bin" "$DEST/config"
# shellcheck source=lib/shared-python.sh
source "$REPO/scripts/lib/shared-python.sh"
install_shared_python "$REPO" "$DEST"
for f in homelab-inbox-task homelab-kitt-assist homelab-kitt-work homelab-kitt-gh homelab-kitt-idea homelab-kitt-session homelab-kitt-door homelab-admin homelab-health; do
  install -m 755 "$REPO/bin/$f" "$DEST/bin/$f"
done
for f in inbox.conf services.conf clients.json idea-context.json admin.conf deploy.conf llm.conf backup.conf; do install -m 644 "$REPO/config/$f" "$DEST/config/$f"; done
# H-025 R1/R2: the runner scripts (round.py, draft.py, route.py), started by the inbox with python3 -I; they call homelab-inbox-task themselves.
install -d -m 755 "$DEST/runner"
rsync -rtp --delete --exclude=__pycache__ --chmod=D755,F644 "$REPO/runner/" "$DEST/runner/"
# H-028 X2: the Python inbox is gone; drop what an older run installed of it (the CLI link, the modules, the old stylesheet).
rm -f /usr/local/bin/homelab-inbox "$DEST/bin/homelab-inbox"
rm -rf "$DEST/bin/homelab_inbox" "$DEST/web"

echo "== Frontend bouwen (H-021): npm nooit als root"
# npm ci and the build run as a throwaway user (systemd-run, DynamicUser), with --ignore-scripts so no package script runs.
# The sources are copied to a staging folder first, so the build never writes in the repo (root's clone) and sees
# nothing but frontend/. The only writable place for the build is its own StateDirectory (ProtectSystem=strict,
# ProtectHome, PrivateTmp, no new privileges). Root only copies the finished dist out; the files end up root-owned,
# 755/644, which inbox-runner (the service) can read. Nothing is installed until the build and its check passed.
command -v node >/dev/null && command -v npm >/dev/null || apt-get install -y -qq nodejs npm
BUILD_NAME=homelab-frontend-build
BUILD_STATE=/var/lib/private/$BUILD_NAME   # StateDirectory of a DynamicUser unit
STAGE=$(mktemp -d /var/tmp/homelab-frontend-src.XXXXXX)
trap 'rm -rf "$STAGE"' EXIT
chmod 755 "$STAGE"   # mktemp -d makes it 0700 (root only): the DynamicUser build could not read /run/frontend-src
rsync -rt --delete --exclude=node_modules --exclude=dist --chmod=D755,F644 "$REPO/frontend/" "$STAGE/"
rm -rf "$BUILD_STATE"   # a clean build every time: no leftovers of an earlier run
systemd-run --quiet --wait --pipe --collect --unit="$BUILD_NAME" \
  -p DynamicUser=yes -p StateDirectory="$BUILD_NAME" -p WorkingDirectory="/var/lib/$BUILD_NAME" \
  -p ProtectSystem=strict -p ProtectHome=yes -p PrivateTmp=yes -p NoNewPrivileges=yes \
  -p BindReadOnlyPaths="$STAGE:/run/frontend-src" \
  -p Environment=HOME="/var/lib/$BUILD_NAME" -p Environment=npm_config_cache="/var/lib/$BUILD_NAME/.npm" \
  -p Environment=CI=1 -p TimeoutStartSec=900 \
  /bin/bash -euo pipefail -c 'cp -r /run/frontend-src/. . && npm ci --ignore-scripts --no-audit --no-fund && npm run build' \
  || { echo "The frontend build failed (see the output above)." >&2; exit 1; }
BUILT="$BUILD_STATE/dist"
if [[ ! -s $BUILT/index.html ]]; then
  echo "The frontend build did not produce a non-empty $BUILT/index.html." >&2
  exit 1
fi
# H-029: the stylesheet and both fonts come from the frontend build; the backend serves no styling of its own.
for pat in '*.css' 'space-grotesk-*.woff2' 'jetbrains-mono-*.woff2'; do
  compgen -G "$BUILT/assets/$pat" >/dev/null \
    || { echo "The frontend build has no $pat in $BUILT/assets." >&2; exit 1; }
done
install -d -m 755 "$DEST/frontend"
rsync -rt --delete --no-owner --no-group --chmod=D755,F644 "$BUILT/" "$DEST/frontend/dist/"
chown -R root:root "$DEST/frontend"
rm -rf "$BUILD_STATE" "$STAGE"
trap - EXIT
[[ -s $DEST/frontend/dist/index.html ]] || { echo "$DEST/frontend/dist/index.html is missing or empty after the install." >&2; exit 1; }
runuser -u inbox-runner -- test -r "$DEST/frontend/dist/index.html" \
  || { echo "inbox-runner cannot read $DEST/frontend/dist/index.html." >&2; exit 1; }

echo "== sudo: inbox-runner mag alleen homelab-inbox-task als inbox draaien"
cat > /etc/sudoers.d/homelab-inbox.tmp <<EOF
# homelab (F-021): de inbox-dienst start taken als inbox; verder niets.
inbox-runner ALL=(inbox) NOPASSWD: $DEST/bin/homelab-inbox-task
EOF
visudo -cf /etc/sudoers.d/homelab-inbox.tmp
chmod 440 /etc/sudoers.d/homelab-inbox.tmp
mv /etc/sudoers.d/homelab-inbox.tmp /etc/sudoers.d/homelab-inbox

echo "== Kitt as an assistant (docs/kitt.md): the lookup run as claude, its door token, the journal for claude"
# Chris's choice (2026-12-09): kitt's lookup run is Claude Code as `claude` (gh, the repos, homelab-admin's list, the
# second brain), started by the inbox with exactly one command. The prompt comes on stdin; sudo passes nothing else.
cat > /etc/sudoers.d/homelab-kitt-assist.tmp <<EOF
# homelab: the inbox (inbox-runner) starts kitt's lookup run as claude; nothing else.
inbox-runner ALL=(claude) NOPASSWD: $DEST/bin/homelab-kitt-assist
EOF
visudo -cf /etc/sudoers.d/homelab-kitt-assist.tmp
chmod 440 /etc/sudoers.d/homelab-kitt-assist.tmp
mv /etc/sudoers.d/homelab-kitt-assist.tmp /etc/sudoers.d/homelab-kitt-assist
# The working session (H-041, docs/kitt-work.md) is started the same way: one command; stdin and stdout carry stream-json
# for as long as the conversation lives.
cat > /etc/sudoers.d/homelab-kitt-work.tmp <<EOF
# homelab: the inbox (inbox-runner) starts kitt's working session as claude; nothing else.
inbox-runner ALL=(claude) NOPASSWD: $DEST/bin/homelab-kitt-work
EOF
visudo -cf /etc/sudoers.d/homelab-kitt-work.tmp
chmod 440 /etc/sudoers.d/homelab-kitt-work.tmp
mv /etc/sudoers.d/homelab-kitt-work.tmp /etc/sudoers.d/homelab-kitt-work
sudo -l -U inbox-runner | grep -q "(claude) NOPASSWD: $DEST/bin/homelab-kitt-work" \
  || { echo "The sudoers line for homelab-kitt-work is missing." >&2; exit 1; }
# The idea run (H-038) is started the same way: one command, the prompt on stdin, web tools only (bin/homelab-kitt-idea).
cat > /etc/sudoers.d/homelab-kitt-idea.tmp <<EOF
# homelab: the inbox (inbox-runner) starts kitt's idea run as claude; nothing else.
inbox-runner ALL=(claude) NOPASSWD: $DEST/bin/homelab-kitt-idea
EOF
visudo -cf /etc/sudoers.d/homelab-kitt-idea.tmp
chmod 440 /etc/sudoers.d/homelab-kitt-idea.tmp
mv /etc/sudoers.d/homelab-kitt-idea.tmp /etc/sudoers.d/homelab-kitt-idea
sudo -l -U inbox-runner | grep -q "(claude) NOPASSWD: $DEST/bin/homelab-kitt-idea" \
  || { echo "The sudoers line for homelab-kitt-idea is missing." >&2; exit 1; }
# Stop and resume of Claude sessions of claude (H-040, docs/kitt-session-control.md): the backend can't signal claude's
# processes, so it asks this one command, which runs as claude and checks the process itself before it signals.
cat > /etc/sudoers.d/homelab-kitt-session.tmp <<EOF
# homelab: the inbox (inbox-runner) stops and resumes Claude sessions of claude; nothing else.
inbox-runner ALL=(claude) NOPASSWD: $DEST/bin/homelab-kitt-session
EOF
visudo -cf /etc/sudoers.d/homelab-kitt-session.tmp
chmod 440 /etc/sudoers.d/homelab-kitt-session.tmp
mv /etc/sudoers.d/homelab-kitt-session.tmp /etc/sudoers.d/homelab-kitt-session
sudo -l -U inbox-runner | grep -q "(claude) NOPASSWD: $DEST/bin/homelab-kitt-session" \
  || { echo "The sudoers line for homelab-kitt-session is missing." >&2; exit 1; }
ln -sfn "$DEST/bin/homelab-kitt-door" /usr/local/bin/homelab-kitt-door   # on the lookup run's PATH
# The door token of the client kitt-assist (config/clients.json): the inbox reads it to check, claude to call.
KITT_ASSIST_TOKEN=/etc/homelab/chat-kitt-assist-token
[[ -s $KITT_ASSIST_TOKEN ]] || ( umask 077; openssl rand -hex 32 > "$KITT_ASSIST_TOKEN" )
chown root:inbox-runner "$KITT_ASSIST_TOKEN"
chmod 640 "$KITT_ASSIST_TOKEN"
setfacl -m u:claude:r "$KITT_ASSIST_TOKEN"
# Logs for the lookup run (journalctl as claude). sudo -u claude picks the group up at once; claude's own login
# sessions after their next login.
id -nG claude | tr ' ' '\n' | grep -qx systemd-journal || usermod -aG systemd-journal claude
sudo -l -U inbox-runner | grep -q "(claude) NOPASSWD: $DEST/bin/homelab-kitt-assist" \
  || { echo "The sudoers line for homelab-kitt-assist is missing." >&2; exit 1; }
runuser -u inbox-runner -- test -r "$KITT_ASSIST_TOKEN" || { echo "inbox-runner can't read $KITT_ASSIST_TOKEN." >&2; exit 1; }
runuser -u claude -- test -r "$KITT_ASSIST_TOKEN" || { echo "claude can't read $KITT_ASSIST_TOKEN." >&2; exit 1; }
runuser -u claude -- test -x /home/claude/.local/bin/claude || { echo "claude has no Claude Code in ~/.local/bin." >&2; exit 1; }

ask_token() { # ask_token <bestand> <eigenaar> <uitleg> <testfunctie>
  local file=$1 owner=$2 help=$3 test=$4 t
  for attempt in 1 2 3; do
    if [[ -s $file ]]; then chown "$owner:$owner" "$file"; chmod 600 "$file"; fi
    if [[ -s $file ]] && $test; then echo "Het token in $file werkt."; return 0; fi
    # No terminal (the automatic re-run by homelab-admin after a merge, or cron): never prompt and never write the
    # file. Reading /dev/tty fails there, and writing the empty answer used to wipe a working token after a single
    # failed check (2026-11-16). Retry the check a few times for a passing hiccup, then stop and leave the file as is.
    if [[ -n ${HOMELAB_RERUN:-} ]] || ! { : </dev/tty; } 2>/dev/null; then
      if [[ -s $file ]] && (( attempt < 3 )); then sleep 15; continue; fi
      echo "The token in $file does not work and there is no terminal to ask for a new one; the file was left as is." >&2
      echo "Run it by hand to paste a new token: sudo bash $REPO/scripts/21-inbox.sh" >&2
      exit 1
    fi
    (( attempt == 3 )) && { echo "Het token voor $file werkt na drie pogingen niet." >&2; exit 1; }
    [[ -s $file ]] && echo "Het token in $file werkt niet."
    echo "$help"
    # Een lang token valt in de terminal vaak over twee regels en komt dan met een regeleinde mee: lees regels tot een
    # lege regel en plak ze aan elkaar.
    echo "Plak het token (je ziet het niet) en druk daarna twee keer op Enter:"
    t=""
    while IFS= read -r -s line </dev/tty; do
      line=$(tr -d '[:space:]' <<<"$line")
      [[ -z $line && -n $t ]] && break
      t+=$line
    done
    echo
    echo "Ontvangen: ${#t} tekens, begint met '${t:0:12}'."
    # Nothing pasted: keep whatever is in the file rather than replacing it with an empty token.
    if [[ -z $t ]]; then echo "Nothing received; $file was left as is."; continue; fi
    (umask 077 && printf '%s\n' "$t" > "$file")
    unset t
  done
}
claude_works() {
  # Het token komt binnen het proces van inbox uit het bestand, niet op de opdrachtregel (die ziet iedereen in ps).
  local out err
  err=$(mktemp)
  out=$(cd / && sudo -u inbox env HOME="$TASK_HOME" bash -c 'CLAUDE_CODE_OAUTH_TOKEN=$(cat /etc/homelab/inbox-claude-token) \
    exec ~/.local/bin/claude -p "Antwoord met alleen het woord: ok" --permission-mode auto' 2>"$err") || true
  if grep -qiw ok <<<"$out"; then rm -f "$err"; return 0; fi
  echo "Claude Code gaf: $(tail -n 5 "$err" | tr '\n' ' ')$(tail -n 3 <<<"$out" | tr '\n' ' ')"
  rm -f "$err"
  return 1
}
github_works() {
  [[ $(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $(cat /etc/homelab/inbox-github-token)" \
       "https://api.github.com/repos/$HOMELAB_REPO") == 200 ]]
}

echo "== Tokens"
ask_token /etc/homelab/inbox-claude-token inbox \
  "Claude Code voor inbox: draai ergens (bijvoorbeeld op Windows, of als claude op de box) 'claude setup-token' en plak het token (begint met sk-ant-oat01-, ruim 100 tekens)." \
  claude_works
ask_token /etc/homelab/inbox-github-token inbox-runner \
  "GitHub voor de inbox: een fine-grained token, All repositories, Contents, Pull requests en Workflows: Read and write; Checks, Commit statuses en Actions: Read-only. Zonder Workflows mislukt het pushen van een taak die een bestand in .github/workflows/ toevoegt." \
  github_works
echo "== Privé repo voor jobs en geheugen ($DATA_REPO)"
# Jobs en geheugen zijn persoonlijk: nooit in een public repo. Bestaat hij niet, maak hem dan (op Windows of als claude):
#   gh repo create $DATA_REPO --private
data=$(curl -s -H "Authorization: Bearer $(cat /etc/homelab/inbox-github-token)" "https://api.github.com/repos/$DATA_REPO")
if ! grep -q '"full_name"' <<<"$data"; then
  echo "Het token van de inbox ziet $DATA_REPO niet. Maak hem privé aan: gh repo create $DATA_REPO --private" >&2
  exit 1
fi
if ! grep -q '"private": *true' <<<"$data"; then
  echo "$DATA_REPO is public: jobs en geheugen horen in een privé repo. Zet hem op privé en draai dit opnieuw." >&2
  exit 1
fi
if ! grep -q '"push": *true' <<<"$data"; then
  echo "Het token van de inbox mag niet schrijven in $DATA_REPO (Contents: Read and write nodig)." >&2
  exit 1
fi
unset data
echo "$DATA_REPO is privé en het token kan erin schrijven."

if [[ ! -s /etc/homelab/inbox-ntfy-token ]]; then
  t=$(runuser -u ntfy -- /usr/local/bin/ntfy token --config /etc/ntfy/server.yml add homelab-bot 2>&1 | grep -o 'tk_[a-z0-9]*')
  [[ -n $t ]] || { echo "Geen ntfy-token gekregen." >&2; exit 1; }
  (umask 077 && printf '%s\n' "$t" > /etc/homelab/inbox-ntfy-token)
  unset t
fi
chown inbox-runner:inbox-runner /etc/homelab/inbox-ntfy-token
chmod 600 /etc/homelab/inbox-ntfy-token

echo "== The inbox is the Java backend (H-028 X2)"
# The old Python unit is gone from the repo. Where an earlier run installed it, stop and remove it; the Java backend
# (scripts/27-backend.sh) owns the inbox port.
if [[ -e /etc/systemd/system/homelab-inbox.service ]]; then
  systemctl disable --now homelab-inbox >/dev/null 2>&1 || true
  rm -f /etc/systemd/system/homelab-inbox.service
  systemctl daemon-reload
fi
# Run by homelab-admin itself (HOMELAB_RERUN): it restarts on its own once the script is done and recorded.
[[ -n ${HOMELAB_RERUN:-} ]] || systemctl restart homelab-admin

echo "== Controle"
if [[ -e /etc/systemd/system/homelab-inbox-backend.service ]]; then
  code=$(curl -s -m 10 -o /dev/null -w '%{http_code}' "http://127.0.0.1:$INBOX_PORT/api/backend/health" || true)
  [[ $code == 200 ]] || { echo "The Java inbox answers on $INBOX_PORT with $code (expected 200); run scripts/27-backend.sh." >&2; exit 1; }
else
  echo "New box: the inbox itself is not installed yet. Next: scripts/28-inbox-db.sh, scripts/32-kitt-cert.sh, scripts/27-backend.sh."
fi
# inbox kan niet bij GitHub-gegevens of bij claude.
for f in /etc/homelab/inbox-github-token /home/claude/.config/gh/hosts.yml /home/claude/dev; do
  if sudo -u inbox test -r "$f"; then echo "inbox kan $f lezen." >&2; exit 1; fi
done
if sudo -u inbox test -w /srv/homelab/repos; then echo "inbox kan in de deploy-clones schrijven." >&2; exit 1; fi
sudo -u inbox-runner sudo -n -u inbox "$DEST/bin/homelab-inbox-task" cleanup 0
# H-016: the Discord bot is part of the rebuild. It needs the inbox account and group (just made above) and starts itself
# once the token and the owner id are in /etc/homelab; without them it is installed but off. Nothing to do per rebuild.
echo "== Discord bot (scripts/26-discord-bot.sh)"
bash "$(dirname "$(readlink -f "$0")")/26-discord-bot.sh"

echo "Klaar. Op je telefoon: http://$TAILNET_NAME:$INBOX_PORT"
