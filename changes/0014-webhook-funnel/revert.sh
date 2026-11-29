#!/usr/bin/env bash
# Turns the webhook path off on Funnel again (H-030): nothing is reachable from the internet afterwards.
set -euo pipefail
tailscale funnel --https=443 --set-path=/github-webhook off || true  # already off is fine; the check below decides
tailscale funnel --https=443 off 2>/dev/null || true  # clears a leftover AllowFunnel key; apply.sh guarantees 443 held only our handler
if tailscale serve status --json | jq -e '[(.AllowFunnel // {}) | to_entries[] | select(.value)] | length > 0' >/dev/null; then
  echo "A funnel is still on." >&2; exit 1
fi
