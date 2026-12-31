#!/usr/bin/env bash
# homelab: H-034, the deployed voice check. Installs bin/homelab-voice-check, its unit, the path unit that homelab-deploy
# triggers after every homelab deploy and the timer (after a start, and daily), then runs the check once so `homelab-health` has a result. Idempotent.
# A failing check does not fail this script: that is the check's job to show (as `voice` in homelab-health).
# Run as: sudo bash /var/lib/homelab/repo/scripts/33-voice-check.sh
# homelab-rerun: root bin/homelab-voice-check bin/homelab-health systemd/homelab-voice-check.service systemd/homelab-voice-check.path systemd/homelab-voice-check.timer
set -euo pipefail
[[ $EUID -eq 0 ]] || { echo "run as root" >&2; exit 1; }
REPO="$(dirname "$(dirname "$(readlink -f "$0")")")"
DEST=/usr/local/lib/homelab
for tool in curl jq setpriv; do command -v "$tool" >/dev/null || { echo "$tool is missing" >&2; exit 1; }; done

install -d -m 755 "$DEST/bin"
install -m 755 "$REPO/bin/homelab-voice-check" "$DEST/bin/homelab-voice-check"
ln -sfn "$DEST/bin/homelab-voice-check" /usr/local/bin/homelab-voice-check
install -m 644 "$REPO/systemd/homelab-voice-check.service" /etc/systemd/system/homelab-voice-check.service
install -m 644 "$REPO/systemd/homelab-voice-check.path" /etc/systemd/system/homelab-voice-check.path
install -m 644 "$REPO/systemd/homelab-voice-check.timer" /etc/systemd/system/homelab-voice-check.timer
install -m 755 "$REPO/bin/homelab-health" "$DEST/bin/homelab-health"
systemctl daemon-reload
systemctl enable --now homelab-voice-check.path homelab-voice-check.timer
systemctl is-active --quiet homelab-voice-check.path
systemctl is-active --quiet homelab-voice-check.timer

systemctl start homelab-voice-check.service || echo "the voice check failed; see: homelab-health | grep voice"
[[ -s /var/lib/homelab-voice-check/last.json ]] || { echo "the voice check left no result" >&2; exit 1; }
echo "ok: voice check installed; last result: $(jq -c '{ok, at}' /var/lib/homelab-voice-check/last.json)"
