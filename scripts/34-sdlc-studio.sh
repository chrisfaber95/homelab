#!/usr/bin/env bash
# homelab: H-013, sdlc-studio. The account `sdlc-studio` its unit runs as, and in the box's PostgreSQL (socket only) the
# role and database `sdlc_studio` (HL-21). The app makes and changes its own tables.
# The unit is deploy/sdlc-studio.service: scripts/18-projects.sh calls this script before it installs the units.
# Run as: sudo bash <homelab-repo>/scripts/34-sdlc-studio.sh
# homelab-rerun: root scripts/34-sdlc-studio.sh scripts/lib/postgres.sh
set -euo pipefail

REPO="$(dirname "$(dirname "$(readlink -f "$0")")")"
ACCOUNT=sdlc-studio
DATABASE=sdlc_studio # also the name of the role

if [[ $EUID -ne 0 ]]; then
  echo "Run with sudo." >&2
  exit 1
fi
# shellcheck source=lib/postgres.sh
source "$REPO/scripts/lib/postgres.sh"

echo "== Account $ACCOUNT"
id "$ACCOUNT" >/dev/null 2>&1 || useradd -r -M -d /nonexistent -s /usr/sbin/nologin -U "$ACCOUNT"

echo "== PostgreSQL: role and database $DATABASE"
pg_install
pg_role "$DATABASE"
pg_database "$DATABASE" "$DATABASE" "TEMPLATE template0 ENCODING 'UTF8' LOCALE 'C.UTF-8'"
pg_allow_account "$DATABASE" "$DATABASE" "$ACCOUNT" homelab_sdlc_studio scripts/34-sdlc-studio.sh

echo "== Check"
pg_check_socket_only
pg_check_access "$DATABASE" "$DATABASE" "$ACCOUNT"
echo "sdlc-studio account and database ready"
