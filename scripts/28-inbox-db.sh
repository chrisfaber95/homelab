#!/usr/bin/env bash
# homelab: H-023 (B2), the PostgreSQL database `inbox` for the Spring Boot backend that will run beside the old inbox.
# PostgreSQL from Ubuntu, unix socket only (Q2, Chris 2026-11-16: no TCP listener at all, `listen_addresses` empty).
# The role `inbox_app` owns the database `inbox` and nothing else: no superuser, no CREATEDB, no CREATEROLE, no
# password. It logs in over /var/run/postgresql by peer authentication, and only for the OS account the backend
# service runs as: `inbox-runner` (pg_ident map `homelab_inbox`, one pg_hba line for this database and this role).
# The cluster is shared with forge, ashfall and the LLM logs (scripts/25-forge.sh, 27-ashfall.sh, 17-llm.sh); this
# script touches none of their roles or databases. It ends with a round trip as the app role and a check that nothing of
# PostgreSQL listens on TCP, and fails loudly otherwise. Docs: docs/inbox-db.md.
# Run as: sudo bash <homelab-repo>/scripts/28-inbox-db.sh
# homelab-rerun: root scripts/28-inbox-db.sh scripts/lib/postgres.sh
set -euo pipefail

REPO="$(dirname "$(dirname "$(readlink -f "$0")")")"
APP_ROLE=inbox_app
APP_DB=inbox
SERVICE_USER=inbox-runner   # the account of homelab-inbox and (B3) homelab-inbox-backend.service
RUNNER_HOME=/var/lib/homelab-inbox

if [[ $EUID -ne 0 ]]; then
  echo "Run with sudo." >&2
  exit 1
fi
# shellcheck source=lib/postgres.sh
source "$REPO/scripts/lib/postgres.sh"

echo "== Account $SERVICE_USER"
# Normally made by scripts/21-inbox.sh (same command); here too, so the order of the scripts does not matter.
id "$SERVICE_USER" >/dev/null 2>&1 || useradd -r -m -d "$RUNNER_HOME" -s /usr/sbin/nologin -U "$SERVICE_USER"

echo "== PostgreSQL (Ubuntu package, unix socket only)"
pg_install

echo "== Role $APP_ROLE and database $APP_DB, for $SERVICE_USER over the socket (peer + map)"
pg_role "$APP_ROLE"
pg_database "$APP_DB" "$APP_ROLE"
pg_allow_account "$APP_DB" "$APP_ROLE" "$SERVICE_USER" homelab_inbox scripts/28-inbox-db.sh

echo "== Controle"
pg_check_socket_only
pg_check_access "$APP_DB" "$APP_ROLE" "$SERVICE_USER"
owner="$(pg_sql postgres "select pg_get_userbyid(datdba) from pg_database where datname = '$APP_DB'")"
[[ $owner == "$APP_ROLE" ]] || { echo "the database $APP_DB is owned by '$owner'" >&2; exit 1; }
# Round trip as the app role, as the backend's account, over the socket: temp table, write, read back, drop.
rt="$(as_account "$SERVICE_USER" psql -AtXq -v ON_ERROR_STOP=1 -U "$APP_ROLE" "$APP_DB" -c "
CREATE TEMP TABLE homelab_roundtrip (id integer PRIMARY KEY, note text NOT NULL);
INSERT INTO homelab_roundtrip VALUES (1, 'round trip');
SELECT note FROM homelab_roundtrip WHERE id = 1;
")" || { echo "the round trip as $APP_ROLE failed" >&2; exit 1; }
[[ $rt == "round trip" ]] || { echo "the round trip read back '$rt'" >&2; exit 1; }
echo "inbox database ready: $APP_DB, role $APP_ROLE (peer, for $SERVICE_USER), no TCP listener"
