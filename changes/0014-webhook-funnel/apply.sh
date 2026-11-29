#!/usr/bin/env bash
# Tailscale Funnel for exactly one path, /github-webhook, forwarding to the webhook receiver on 127.0.0.1:8140 (H-030)
#
# The one written exception to "nothing reachable from the internet" (CLAUDE.md, docs/projects.md, docs/webhook.md): GitHub's
# webhooks come from the internet. Funnel can only listen on 443, 8443 or 10000; this uses 443. On it there is a handler for the
# one path and nothing else: any other path gets tailscaled's own 404 and never reaches the inbox, the homelab page or an app.
# The receiver (bin/homelab-webhook) checks the signature itself and answers only POST /github-webhook.
#
# Safety: refuses to run (nothing changed) unless the receiver is active on 8140 and a secret exists, if anything else is already
# served on 443, or if a funnel is on for anything else. After switching it on it checks that the funnel config is exactly this
# one path and nothing more, and turns Funnel off again if not. Needs Funnel allowed for this node in the tailnet policy
# (nodeAttrs funnel, Tailscale admin console) and HTTPS certificates enabled; without them tailscale says so and this fails.
# Idempotent: the same command again gives the same config. Rollback: revert.sh.
set -euo pipefail

PATH_=/github-webhook
PORT=443
TARGET=http://127.0.0.1:8140$PATH_
SECRET=/etc/homelab/webhook-secret
[[ $EUID -eq 0 ]] || { echo "Run as root." >&2; exit 1; }

systemctl is-active --quiet homelab-webhook.service \
  || { echo "homelab-webhook is not running: run scripts/29-webhook.sh and changes/0013-webhook-secret first." >&2; exit 1; }
[[ -s $SECRET && $(stat -c '%a %U' "$SECRET") == "600 homelab-webhook" ]] \
  || { echo "$SECRET is missing, not 0600 or not owned by homelab-webhook: run changes/0013-webhook-secret first." >&2; exit 1; }

# What the funnel config is allowed to contain: only the key host:443 with only the one handler.
only_ours() {
  tailscale serve status --json | jq -e --arg p "$PATH_" --arg t "$TARGET" '
    ([(.AllowFunnel // {}) | to_entries[] | select(.value)] | map(.key)) as $f
    | ($f | length) == 1 and ($f[0] | endswith(":443"))
    and (.Web[$f[0]].Handlers | keys) == [$p]
    and .Web[$f[0]].Handlers[$p].Proxy == $t
    and ((.TCP // {}) | .["443"].HTTPS == true)' >/dev/null
}
funnel_keys() { tailscale serve status --json | jq -r '[(.AllowFunnel // {}) | to_entries[] | select(.value) | .key] | .[]'; }

# Before: no funnel yet, or exactly ours; nothing else served on 443.
if [[ -n $(funnel_keys) ]] && ! only_ours; then
  echo "A funnel is already on for something else: $(funnel_keys | paste -sd' '). Refusing." >&2; exit 1
fi
if ! only_ours && tailscale serve status --json | jq -e '[(.Web // {}) | to_entries[] | select(.key | endswith(":443"))] | length > 0' >/dev/null; then
  echo "Something else is already served on 443; the funnel would expose it. Refusing." >&2; exit 1
fi

# --yes: no prompt. timeout: without Funnel permission in the tailnet policy tailscale waits for a click in a browser.
timeout 60 tailscale funnel --bg --yes --https="$PORT" --set-path="$PATH_" "$TARGET" \
  || { echo "tailscale funnel failed (is Funnel allowed for this node in the Tailscale admin console?)." >&2; exit 1; }

if ! only_ours; then
  # Only our own handler is switched off; `funnel reset` would also remove the tailnet-only serve entries (8111, 8113).
  tailscale funnel --https="$PORT" --set-path="$PATH_" off \
    || echo "COULD NOT SWITCH THE FUNNEL OFF: run 'tailscale funnel status' now." >&2
  echo "The funnel config is not exactly the one path." >&2
  exit 1
fi
echo "ok: Funnel on https://$(tailscale status --json | jq -r '.Self.DNSName | rtrimstr(".")')$PATH_ only, forwarding to $TARGET"
