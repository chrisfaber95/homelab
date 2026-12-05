#!/usr/bin/env bash
# homelab: H-033, HTTPS for kitt. Installs bin/homelab-kitt-cert and its daily timer, and fetches the first Tailscale
# certificate for the gate (docs/kitt.md, "HTTPS"). Idempotent. The gate reads /var/lib/homelab-kitt-cert and does not
# listen until a certificate is there, so run this before (or right after) the backend restarts with the new config.
# Needs "HTTPS Certificates" on for the tailnet (Tailscale admin console, a manual step); without it this script says so.
# Run as: sudo bash /var/lib/homelab/repo/scripts/32-kitt-cert.sh
# homelab-rerun: root bin/homelab-kitt-cert systemd/homelab-kitt-cert.service systemd/homelab-kitt-cert.timer
set -euo pipefail
[[ $EUID -eq 0 ]] || { echo "run as root" >&2; exit 1; }
REPO="$(dirname "$(dirname "$(readlink -f "$0")")")"
DEST=/usr/local/lib/homelab
for tool in tailscale jq openssl; do command -v "$tool" >/dev/null || { echo "$tool is missing" >&2; exit 1; }; done
id inbox-runner >/dev/null 2>&1 || { echo "account inbox-runner is missing: run scripts/21-inbox.sh first" >&2; exit 1; }

install -d -m 755 "$DEST/bin"
install -m 755 "$REPO/bin/homelab-kitt-cert" "$DEST/bin/homelab-kitt-cert"
install -m 644 "$REPO/systemd/homelab-kitt-cert.service" /etc/systemd/system/homelab-kitt-cert.service
install -m 644 "$REPO/systemd/homelab-kitt-cert.timer" /etc/systemd/system/homelab-kitt-cert.timer
systemctl daemon-reload

"$DEST/bin/homelab-kitt-cert" \
  || { echo "could not get the certificate: is 'HTTPS Certificates' on for the tailnet (tailscale status --json | jq .CertDomains must not be null)?" >&2; exit 1; }
systemctl enable --now homelab-kitt-cert.timer
systemctl is-enabled --quiet homelab-kitt-cert.timer
[[ -s /var/lib/homelab-kitt-cert/fullchain.pem && -s /var/lib/homelab-kitt-cert/key.pem ]]
echo "ok: certificate in /var/lib/homelab-kitt-cert, renewal timer $(systemctl is-active homelab-kitt-cert.timer)"
