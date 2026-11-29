#!/usr/bin/env bash
# deploy ntfy token (H-030): /etc/homelab/deploy-ntfy-token, so homelab-deploy can send the red-CI message
#
# homelab-deploy runs as the account deploy and can't read /etc/homelab/ntfy-token (root only). Like the inbox
# (scripts/21-inbox.sh) it gets its own token of the ntfy user homelab-bot, readable only by deploy. Idempotent: an
# existing, non-empty token file is kept.
set -euo pipefail

f=/etc/homelab/deploy-ntfy-token
if [[ ! -s $f ]]; then
  t=$(runuser -u ntfy -- /usr/local/bin/ntfy token --config /etc/ntfy/server.yml add homelab-bot 2>&1 | grep -o 'tk_[a-z0-9]*') || true
  [[ -n ${t:-} ]] || { echo "No ntfy token received." >&2; exit 1; }
  (umask 077 && printf '%s\n' "$t" > "$f")
  unset t
fi
chown deploy:deploy "$f"
chmod 600 "$f"
[[ -s $f && $(stat -c %a "$f") == 600 ]]
echo "ok: $f"
