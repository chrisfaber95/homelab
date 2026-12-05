#!/usr/bin/env bash
# kitt over HTTPS (H-033): fetch the Tailscale certificate for the gate and start its daily renewal timer
#
# Why: browsers only open the microphone on HTTPS. The kitt gate (KittGate, in the inbox) serves HTTPS itself on 8121 with a Tailscale
# certificate, never on a Funnel port, and the old plain-HTTP address stops answering when the backend restarts with the new
# KITT_GATE_TLS_DIR. This runs scripts/32-kitt-cert.sh (a new script has no baseline yet, so homelab-admin would not run it by
# itself, docs/admin.md), which installs bin/homelab-kitt-cert and homelab-kitt-cert.{service,timer}, gets the first certificate into
# /var/lib/homelab-kitt-cert and enables the timer. Until the certificate exists the gate does not listen (it never falls back to HTTP).
# Needs "HTTPS Certificates" on for the tailnet (Tailscale admin console, a manual step; it publishes the node name in the public
# Certificate Transparency logs). Without it this fails and says so; run it again after switching it on.
# No ufw change (8121 is inside 8100:8199 on tailscale0) and no tailscale serve or funnel. Idempotent. Rollback: revert.sh.
set -euo pipefail
[[ $EUID -eq 0 ]] || { echo "Run as root." >&2; exit 1; }
REPO="$(dirname "$(dirname "$(dirname "$(readlink -f "$0")")")")"
bash "$REPO/scripts/32-kitt-cert.sh"
