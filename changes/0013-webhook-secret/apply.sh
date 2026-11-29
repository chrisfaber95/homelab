#!/usr/bin/env bash
# webhook secret (H-030): writes /etc/homelab/webhook-secret once (0600, owner homelab-webhook), never prints it
#
# The shared secret of the GitHub webhook (docs/webhook.md). Only the receiver's account reads it (and root, who sets up the
# webhooks on GitHub). An existing, non-empty secret is never replaced: a second run only checks owner and mode. The value is
# never echoed, logged or put in a command line; it goes from openssl straight into a file made with umask 077.
# Needs scripts/29-webhook.sh to have run (the account homelab-webhook). After writing, the receiver is (re)started.
set -euo pipefail

f=/etc/homelab/webhook-secret
user=homelab-webhook
[[ $EUID -eq 0 ]] || { echo "Run as root." >&2; exit 1; }
id "$user" >/dev/null 2>&1 \
  || { echo "The account $user does not exist yet: run scripts/29-webhook.sh first, then this change again." >&2; exit 1; }

written=0
if [[ ! -s $f ]]; then
  install -d -m 755 -o root -g root /etc/homelab
  tmp=$(umask 077 && mktemp /etc/homelab/.webhook-secret.XXXXXX)
  trap 'rm -f "$tmp"' EXIT
  openssl rand -hex 32 > "$tmp"
  [[ $(wc -c < "$tmp") -ge 64 ]] || { echo "No secret generated." >&2; exit 1; }
  chown "$user:$user" "$tmp"
  chmod 600 "$tmp"
  mv -f "$tmp" "$f"
  written=1
fi
chown "$user:$user" "$f"
chmod 600 "$f"

[[ -s $f && $(stat -c '%a %U' "$f") == "600 $user" ]] \
  || { echo "$f is not 0600 and owned by $user." >&2; exit 1; }
if (( written )) && systemctl cat homelab-webhook.service >/dev/null 2>&1; then
  systemctl restart homelab-webhook.service
  sleep 1
  systemctl is-active --quiet homelab-webhook.service \
    || { echo "homelab-webhook did not start after the secret was written." >&2; exit 1; }
fi
state=kept; (( written )) && state=written
echo "ok: $f ($state, 0600, owner $user)"
