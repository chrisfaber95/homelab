#!/usr/bin/env bash
# kitt over HTTPS rollback: stop the renewal timer and remove the certificate files
#
# After this the gate has no certificate and does not listen (it never serves HTTP while KITT_GATE_TLS_DIR is set). To serve plain HTTP
# again, revert the PR (KITT_GATE_TLS_DIR empty in config/inbox.conf) and restart homelab-inbox-backend.
set -euo pipefail
[[ $EUID -eq 0 ]] || { echo "Run as root." >&2; exit 1; }
systemctl disable --now homelab-kitt-cert.timer 2>/dev/null || true
rm -f /etc/systemd/system/homelab-kitt-cert.timer /etc/systemd/system/homelab-kitt-cert.service \
      /usr/local/lib/homelab/bin/homelab-kitt-cert
systemctl daemon-reload
rm -rf /var/lib/homelab-kitt-cert
echo "ok: kitt certificate renewal and files removed"
