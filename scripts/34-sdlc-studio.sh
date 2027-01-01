#!/usr/bin/env bash
# homelab: H-013, sdlc-studio. The account `sdlc-studio` its unit runs as, and in the box's PostgreSQL (socket only) the
# role and database `sdlc_studio` (HL-21). The app makes and changes its own tables. Once its old SQLite file has been
# imported, that file is kept for 30 more days and then removed.
# The unit is deploy/sdlc-studio.service: scripts/18-projects.sh calls this script before it installs the units.
# Run as: sudo bash <homelab-repo>/scripts/34-sdlc-studio.sh
# homelab-rerun: root scripts/34-sdlc-studio.sh scripts/lib/postgres.sh scripts/lib/old-files.sh
set -euo pipefail

REPO="$(dirname "$(dirname "$(readlink -f "$0")")")"
ACCOUNT=sdlc-studio
DATABASE=sdlc_studio # also the name of the role
OLD_FILE=/var/lib/sdlc-studio/sdlc-studio.db
OLD_FOLDER=/var/lib/homelab/sdlc-studio-sqlite

if [[ $EUID -ne 0 ]]; then
  echo "Run with sudo." >&2
  exit 1
fi
# shellcheck source=lib/postgres.sh
source "$REPO/scripts/lib/postgres.sh"
# shellcheck source=lib/old-files.sh
source "$REPO/scripts/lib/old-files.sh"

echo "== Account $ACCOUNT"
id "$ACCOUNT" >/dev/null 2>&1 || useradd -r -M -d /nonexistent -s /usr/sbin/nologin -U "$ACCOUNT"

echo "== PostgreSQL: role and database $DATABASE"
pg_install
pg_role "$DATABASE"
pg_database "$DATABASE" "$DATABASE" "TEMPLATE template0 ENCODING 'UTF8' LOCALE 'C.UTF-8'"
pg_allow_account "$DATABASE" "$DATABASE" "$ACCOUNT" homelab_sdlc_studio scripts/34-sdlc-studio.sh

echo "== Old SQLite file"
imported=f
if [[ -n $(pg_sql "$DATABASE" "select to_regclass('public.sqlite_import')") ]]; then
  imported="$(pg_sql "$DATABASE" "select exists (select 1 from sqlite_import)")"
fi
if [[ $imported == t ]]; then
  keep_old_files sdlc-studio-sqlite "$OLD_FOLDER" root "$OLD_FILE" "$OLD_FILE-wal" "$OLD_FILE-shm"
else
  echo "not imported yet: left where it is"
fi

echo "== Check"
pg_check_socket_only
pg_check_access "$DATABASE" "$DATABASE" "$ACCOUNT"
echo "sdlc-studio account and database ready"
