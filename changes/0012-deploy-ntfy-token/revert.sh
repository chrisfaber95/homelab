#!/usr/bin/env bash
# remove the deploy ntfy token file (the token stays in ntfy's user database; revoke it there if needed)
set -euo pipefail
rm -f /etc/homelab/deploy-ntfy-token
