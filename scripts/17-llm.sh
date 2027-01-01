#!/usr/bin/env bash
# homelab: checklist stap 13, F-017. Ollama (vastgepind) en de LLM-helper `llm-helper` op poort LLM_PORT.
# Ollama luistert alleen op 127.0.0.1; de helper is via ufw alleen bereikbaar via tailscale0.
# Niet via ollama.com/install.sh: dat installeert zelf cuda-drivers als het de GPU niet herkent.
# Ook de LLM-router (H-012, docs/router.md): dienst `llm-router` op ROUTER_PORT, als ROUTER_USER (daar is de claude-CLI
# ingelogd), en de client `llm-route`.
# Opnieuw draaien na elke wijziging aan llm/, bin/llm, bin/llm-route, config/llm.conf of config/router.json.
# The two services also use python/homelab_shared (settings, tailnet), installed next to llm/.
# Draai als: sudo bash /home/claude/homelab/scripts/17-llm.sh
# The logs of both are in the PostgreSQL database `llm` (HL-18): scripts/lib/llm-db.sh.
# homelab-rerun: root bin/llm bin/llm-route llm python/homelab_shared/settings.py python/homelab_shared/tailnet.py config/llm.conf config/router.json scripts/lib/shared-python.sh scripts/lib/llm-db.sh scripts/lib/postgres.sh scripts/lib/old-files.sh
set -euo pipefail

REPO="$(dirname "$(dirname "$(readlink -f "$0")")")"
DEST=/usr/local/lib/homelab

if [[ $EUID -ne 0 ]]; then
  echo "Draai met sudo." >&2
  exit 1
fi
# shellcheck source=../config/llm.conf
source "$REPO/config/llm.conf"
# shellcheck source=lib/postgres.sh
source "$REPO/scripts/lib/postgres.sh"
# shellcheck source=lib/old-files.sh
source "$REPO/scripts/lib/old-files.sh"
# shellcheck source=lib/llm-db.sh
source "$REPO/scripts/lib/llm-db.sh"
# shellcheck source=lib/shared-python.sh
source "$REPO/scripts/lib/shared-python.sh"

echo "== Ollama $OLLAMA_VERSION"
if [[ "$(/usr/local/bin/ollama --version 2>/dev/null | grep -o '[0-9][0-9.]*$' || true)" == "$OLLAMA_VERSION" ]]; then
  echo "Staat er al."
else
  command -v zstd >/dev/null || apt-get install -y zstd
  tmp=$(mktemp -d)
  trap 'rm -rf "$tmp"' EXIT
  curl -fL --progress-bar -o "$tmp/ollama.tar.zst" \
    "https://github.com/ollama/ollama/releases/download/v$OLLAMA_VERSION/ollama-linux-amd64.tar.zst"
  echo "$OLLAMA_SHA256  $tmp/ollama.tar.zst" | sha256sum -c -
  systemctl stop ollama 2>/dev/null || true
  rm -rf /usr/local/lib/ollama
  zstd -dc "$tmp/ollama.tar.zst" | tar -xf - -C /usr/local
fi
/usr/local/bin/ollama --version 2>/dev/null | grep -q "$OLLAMA_VERSION"

id ollama >/dev/null 2>&1 || useradd -r -s /bin/false -U -m -d /usr/share/ollama ollama
for g in render video; do getent group "$g" >/dev/null && usermod -a -G "$g" ollama; done

cat > /etc/systemd/system/ollama.service <<'UNIT'
[Unit]
Description=Ollama (homelab, F-017)
After=network-online.target

[Service]
ExecStart=/usr/local/bin/ollama serve
User=ollama
Group=ollama
Environment=OLLAMA_HOST=127.0.0.1:11434
Restart=always
RestartSec=3

[Install]
WantedBy=multi-user.target
UNIT

echo "== Log database (PostgreSQL, unix socket only)"
id "$ROUTER_USER" >/dev/null
llm_log_database "$REPO" "$ROUTER_USER"

echo "== LLM-helper installeren naar $DEST"
install -d -m 755 "$DEST/bin" "$DEST/llm" "$DEST/config"
install -m 755 "$REPO/bin/llm" "$DEST/bin/llm"
install_shared_python "$REPO" "$DEST"
rm -f "$DEST"/llm/*.py  # no module stays behind that the repo no longer has
install -m 644 "$REPO"/llm/*.py "$DEST/llm/"
install -m 644 "$REPO/config/llm.conf" "$DEST/config/llm.conf"
install -m 644 "$REPO/config/router.json" "$DEST/config/router.json"
install -m 755 "$REPO/bin/llm-route" "$DEST/bin/llm-route"
ln -sfn "$DEST/bin/llm" /usr/local/bin/llm
ln -sfn "$DEST/bin/llm-route" /usr/local/bin/llm-route

cat > /etc/systemd/system/llm-helper.service <<UNIT
[Unit]
Description=LLM-helper (homelab, F-017)
After=ollama.service llm-router.service tailscaled.service postgresql.service
Wants=ollama.service llm-router.service postgresql.service

[Service]
ExecStart=/usr/bin/python3 $DEST/llm/helper.py
# A fixed account, not DynamicUser: PostgreSQL trusts it by name.
User=$LLM_HELPER_USER
Restart=always
RestartSec=3
NoNewPrivileges=yes
ProtectSystem=strict
ProtectHome=yes
PrivateTmp=yes
RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX

[Install]
WantedBy=multi-user.target
UNIT

# The router runs as a real user, not DynamicUser: the claude CLI needs that user's login (Pro subscription).
# No API key anywhere; the router also removes ANTHROPIC_API_KEY from the environment of the CLI.
cat > /etc/systemd/system/llm-router.service <<UNIT
[Unit]
Description=LLM router (homelab, H-012)
After=ollama.service tailscaled.service postgresql.service
Wants=ollama.service postgresql.service

[Service]
ExecStart=/usr/bin/python3 $DEST/llm/router.py
User=$ROUTER_USER
Environment=ROUTER_CONFIG=$DEST/config/router.json
Environment=PATH=/home/$ROUTER_USER/.local/bin:/usr/local/bin:/usr/bin:/bin
Restart=always
RestartSec=3
NoNewPrivileges=yes
ProtectSystem=strict
PrivateTmp=yes
RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX

[Install]
WantedBy=multi-user.target
UNIT

systemctl daemon-reload
echo "== Old SQLite logs"
import_failed=
llm_import_old_logs "$REPO" || import_failed=1  # the services start again either way; the script fails at the end
systemctl enable ollama llm-router llm-helper
systemctl restart ollama llm-router llm-helper

echo "== Firewall: helper alleen via het tailnet"
ufw allow in on tailscale0 to any port "$LLM_PORT" proto tcp comment 'llm-helper tailnet'
ufw allow in on tailscale0 to any port "$ROUTER_PORT" proto tcp comment 'llm-router tailnet'

echo "== Model $LLM_MODEL"
for _ in $(seq 30); do curl -fsS http://127.0.0.1:11434/api/version >/dev/null 2>&1 && break; sleep 1; done
/usr/local/bin/ollama pull "$LLM_MODEL"

echo "== Controle"
systemctl is-active ollama llm-helper
ufw status | grep -E "^$LLM_PORT/tcp on tailscale0 +ALLOW"
ufw status | grep -E "^$ROUTER_PORT/tcp on tailscale0 +ALLOW"
ss -Htln "sport = :11434" | grep -q '127.0.0.1:11434' || { echo "Ollama luistert niet (alleen) op 127.0.0.1." >&2; exit 1; }
for _ in $(seq 15); do curl -fsS "http://127.0.0.1:$LLM_PORT/health" >/dev/null 2>&1 && break; sleep 1; done
curl -fsS "http://127.0.0.1:$LLM_PORT/health"; echo
for _ in $(seq 15); do curl -fsS "http://127.0.0.1:$ROUTER_PORT/health" >/dev/null 2>&1 && break; sleep 1; done
curl -fsS "http://127.0.0.1:$ROUTER_PORT/health"; echo
llm_check_logs "$ROUTER_USER"
for port in "$LLM_PORT" "$ROUTER_PORT"; do
  curl -fsS "http://127.0.0.1:$port/health" | grep -q '"log": {"ok": true' \
    || { echo "The service on port $port cannot write its log." >&2; exit 1; }
done
echo "Zeg dit is een test." | sudo -u "${SUDO_USER:-nobody}" -- llm --caller install --url "http://127.0.0.1:$LLM_PORT" summarize
# Een easy-verzoek via de router (alleen het lokale model; claude wordt hier niet aangeroepen).
echo "Zeg dit is een test." | sudo -u "${SUDO_USER:-nobody}" -- llm-route --url "http://127.0.0.1:$ROUTER_PORT" ask --caller install --tier easy --job summarize
/usr/local/bin/ollama ps
[[ -z $import_failed ]] || { echo "The old SQLite logs are not imported, see above; they are still in place." >&2; exit 1; }
echo "Klaar: llm, llm-helper en llm-router draaien. In de PROCESSOR-kolom hierboven hoort 100% GPU te staan."
