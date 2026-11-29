#!/usr/bin/env bash
# homelab: H-030, the GitHub webhook receiver (docs/webhook.md). Creates the account `homelab-webhook`, installs
# bin/homelab-webhook and its unit, and starts it when the secret file exists. The secret (/etc/homelab/webhook-secret,
# 0600, owner homelab-webhook) is written by a later changes/ script, never here. Localhost only: no ufw rule.
# Run as: sudo bash /var/lib/homelab/repo/scripts/29-webhook.sh
# homelab-rerun: root bin/homelab-webhook systemd/homelab-webhook.service
set -euo pipefail
[[ $EUID -eq 0 ]] || { echo "run as root" >&2; exit 1; }
REPO="$(dirname "$(dirname "$(readlink -f "$0")")")"
DEST=/usr/local/lib/homelab
SECRET=/etc/homelab/webhook-secret

id homelab-webhook >/dev/null 2>&1 || useradd -r -M -d /nonexistent -s /usr/sbin/nologin -U homelab-webhook
install -d -m 755 "$DEST/bin"
install -m 755 "$REPO/bin/homelab-webhook" "$DEST/bin/homelab-webhook"
install -m 644 "$REPO/systemd/homelab-webhook.service" /etc/systemd/system/homelab-webhook.service
systemctl daemon-reload
systemctl enable homelab-webhook.service
if [[ -s $SECRET ]]; then
  systemctl restart homelab-webhook.service
  sleep 1
  systemctl is-active homelab-webhook.service
else
  echo "no $SECRET yet: the unit is enabled but not started (the secret comes from a changes/ script)"
fi
