#!/usr/bin/env bash
# Removes the webhook secret: the receiver stops starting, and GitHub's webhooks need the next secret (docs/webhook.md).
set -euo pipefail
systemctl stop homelab-webhook.service 2>/dev/null || true
rm -f /etc/homelab/webhook-secret
