# shellcheck shell=bash
# The box's PostgreSQL for the install scripts: one server for every service, on its unix socket only (Q2, Chris
# 2026-11-16: no TCP listener at all). PostgreSQL trusts the account a service runs as (peer
# authentication), for one role in one database, so there is no login to store. Every function may run again and changes nothing the second time.

# From /, never from root's or the caller's directory (the other accounts cannot read those).
as_postgres() { (cd / && runuser -u postgres -- "$@"); }
as_account() { local account=$1; shift; (cd / && runuser -u "$account" -- "$@"); }

pg_sql() { as_postgres psql -AtXq -v ON_ERROR_STOP=1 -d "$1" -c "$2"; } # pg_sql <database> <statement>

pg_ready() { # wait until the server answers on its socket
  for _ in $(seq 1 15); do
    if as_postgres pg_isready -q; then return 0; fi
    sleep 2
  done
  echo "PostgreSQL does not answer on its unix socket" >&2
  return 1
}

# What the running server says, whatever another config file says.
pg_show() { as_postgres psql -AtXc "show $1"; }

# pg_install: PostgreSQL from Ubuntu, unix socket only. scripts/25-forge.sh writes the same two files.
pg_install() {
  local config_file conf_dir dropin
  # A new cluster takes its settings from createcluster.d, so its very first start is socket-only already.
  install -d -m 755 -o root -g root /etc/postgresql-common/createcluster.d
  _pg_socket_only /etc/postgresql-common/createcluster.d/homelab-socket-only.conf
  if ! dpkg -s postgresql >/dev/null 2>&1; then
    apt-get update -q
    DEBIAN_FRONTEND=noninteractive apt-get install -y -q postgresql
  fi
  systemctl enable -q postgresql
  systemctl is-active --quiet postgresql || systemctl start postgresql
  pg_ready
  # A cluster that existed before (or did not take the setting above): the same in its conf.d.
  config_file="$(pg_show config_file)"
  [[ -n $config_file ]] || { echo "PostgreSQL did not say where its config file is" >&2; return 1; }
  conf_dir="$(dirname "$config_file")/conf.d"
  [[ -d $conf_dir ]] || { echo "PostgreSQL has no conf.d directory at $conf_dir" >&2; return 1; }
  dropin="$conf_dir/homelab-socket-only.conf"
  if [[ ! -e $dropin ]] || ! grep -qx "listen_addresses = ''" "$dropin"; then _pg_socket_only "$dropin"; fi
  if [[ -n $(pg_show listen_addresses) ]]; then
    systemctl restart postgresql
    pg_ready
  fi
}

_pg_socket_only() {
  printf '%s\n' '# homelab (scripts/25-forge.sh): unix socket only, no TCP port.' "listen_addresses = ''" > "$1"
  chmod 644 "$1"
}

# pg_role <role>: may log in and nothing more. Set on every run, so a role that somehow got more loses it again.
pg_role() {
  if [[ -z $(pg_sql postgres "select 1 from pg_roles where rolname = '$1'") ]]; then pg_sql postgres "CREATE ROLE $1"; fi
  pg_sql postgres "ALTER ROLE $1 LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS"
}

# pg_database <database> <owner> [create options]: made when missing, never dropped or made again. Nobody but its owner
# (and `postgres`) connects to it until pg_allow_account says so.
pg_database() {
  if [[ -z $(pg_sql postgres "select 1 from pg_database where datname = '$1'") ]]; then
    pg_sql postgres "CREATE DATABASE $1 OWNER $2 ${3:-}"
  fi
  pg_sql postgres "ALTER DATABASE $1 OWNER TO $2"
  pg_sql postgres "REVOKE ALL ON DATABASE $1 FROM PUBLIC"
}

# pg_allow_account <database> <role> <account> <map> <who asks>: that account logs in as that role, only to that database.
pg_allow_account() {
  local database=$1 role=$2 account=$3 map=$4 label=$5 hba_file ident_file hba_line ident_line bad
  pg_sql postgres "GRANT CONNECT ON DATABASE $database TO $role"
  hba_file="$(pg_show hba_file)"
  ident_file="$(pg_show ident_file)"
  [[ -f $hba_file && -f $ident_file ]] || { echo "cannot find pg_hba.conf or pg_ident.conf" >&2; return 1; }
  hba_line="local   $database   $role   peer map=$map"
  ident_line="$map   $account   $role"
  if ! grep -qxF "$ident_line" "$ident_file"; then
    printf '# homelab (%s): %s may be %s, and only that.\n%s\n' "$label" "$account" "$role" "$ident_line" >> "$ident_file"
  fi
  if ! grep -qxF "$hba_line" "$hba_file"; then _pg_first_rule "$hba_file" "$hba_line" "$label"; fi
  pg_sql postgres 'select pg_reload_conf()' >/dev/null
  sleep 1
  bad="$(pg_sql postgres "select count(*) from pg_hba_file_rules where error is not null")"
  [[ $bad == 0 ]] || { echo "pg_hba.conf has $bad rule(s) with an error: fix it before going on" >&2; return 1; }
}

# First match wins, so the line goes before the first rule (the default `local all all peer` would otherwise answer first
# and refuse the mapping). Written to a temp file next to the original, then moved over it.
_pg_first_rule() { # _pg_first_rule <file> <line> <who asks>
  local file=$1 tmp
  tmp="$(mktemp "$file.XXXXXX")"
  awk -v line="$2" -v label="$3" '
    !done && $0 !~ /^[[:space:]]*(#|$)/ { print "# homelab (" label "): peer authentication through the map."; print line; done = 1 }
    { print }
    END { if (!done) { print line } }' "$file" > "$tmp"
  chown --reference="$file" "$tmp"
  chmod --reference="$file" "$tmp"
  mv "$tmp" "$file"
}

# pg_migrate <database> <folder>: runs each NNN_name.sql once, in order of number, each in one transaction together with
# the note that it ran. A file that changed after it ran is an error: add a new one instead.
pg_migrate() {
  local database=$1 file name sum known
  pg_sql "$database" "SET client_min_messages = warning; CREATE TABLE IF NOT EXISTS schema_migrations
    (name text PRIMARY KEY, sha256 text NOT NULL, applied_at timestamptz NOT NULL DEFAULT now())"
  for file in "$2"/[0-9][0-9][0-9]_*.sql; do
    name="$(basename "$file" .sql)"
    sum="$(sha256sum < "$file" | cut -d' ' -f1)"
    known="$(pg_sql "$database" "select sha256 from schema_migrations where name = '$name'")"
    [[ $known != "$sum" ]] || continue
    [[ -z $known ]] || { echo "$file changed after it ran on $database: add a new file instead" >&2; return 1; }
    { cat "$file"; printf "\nINSERT INTO schema_migrations (name, sha256) VALUES ('%s', '%s');\n" "$name" "$sum"; } \
      | as_postgres psql -AtXq -v ON_ERROR_STOP=1 --single-transaction -d "$database" >/dev/null
    echo "schema: $name"
  done
}

# Still socket only, in the running server and in the list of listeners. The list is read first, so a failing `ss` is an
# error instead of looking like "no listener".
pg_check_socket_only() {
  local listen listeners
  listen="$(pg_show listen_addresses)" || { echo "cannot ask PostgreSQL what it listens on" >&2; return 1; }
  [[ -z $listen ]] || { echo "PostgreSQL listens on '$listen': it must be unix socket only (Q2)." >&2; return 1; }
  listeners="$(ss -ltnpH)" || { echo "cannot list what listens on TCP" >&2; return 1; }
  if grep -Eq 'postgres|:5432[[:space:]]' <<<"$listeners"; then
    echo "Something listens on PostgreSQL's TCP port: it must be unix socket only (Q2)." >&2
    return 1
  fi
}

# pg_check_access <database> <role> <account>: the role has no right too many, the account gets in as that role over the
# socket, and it gets no further than its own database.
pg_check_access() {
  local database=$1 role=$2 account=$3 rights who
  rights="$(pg_sql postgres "select rolcanlogin, rolcreatedb, rolsuper, rolcreaterole, rolreplication, rolbypassrls, (select count(*) from pg_auth_members m where m.member = r.oid) from pg_roles r where rolname = '$role'")"
  [[ $rights == "t|f|f|f|f|f|0" ]] || { echo "the PostgreSQL role $role has other rights than expected: $rights" >&2; return 1; }
  as_account "$account" true || { echo "cannot run anything as $account" >&2; return 1; }
  who="$(as_account "$account" psql -AtXc 'select current_user' -U "$role" "$database")" \
    || { echo "$account cannot log in to $database as $role over the socket" >&2; return 1; }
  [[ $who == "$role" ]] || { echo "$account logs in to PostgreSQL as '$who'" >&2; return 1; }
  if as_account "$account" psql -AtXq -U "$role" -c 'select 1' postgres >/dev/null 2>&1; then
    echo "$role can connect to the database postgres: it may only use $database" >&2
    return 1
  fi
}
