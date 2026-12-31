# shellcheck shell=bash
# The PostgreSQL database `llm` for scripts/17-llm.sh: the logs of the LLM router and the LLM helper (HL-18). Needs
# scripts/lib/postgres.sh. The tables are in llm/sql/. Each service has its own account and role, and a role may only add
# and read log rows.
LLM_HELPER_USER=llm-helper
# The SQLite files from before, and where they stay for 30 days.
LLM_ROUTER_SQLITE=/var/lib/llm-router/router.db
LLM_HELPER_SQLITE=/var/lib/llm-helper/usage.db
LLM_OLD_LOGS=/var/lib/homelab/llm-sqlite
LLM_TMPFILES=/etc/tmpfiles.d/homelab-llm-sqlite.conf

# llm_log_database <repo> <account of the router>
llm_log_database() {
  local repo=$1 router_user=$2
  pg_install
  dpkg -s python3-psycopg2 >/dev/null 2>&1 || DEBIAN_FRONTEND=noninteractive apt-get install -y -q python3-psycopg2
  pg_role llm_router
  pg_role llm_helper
  pg_database llm postgres "TEMPLATE template0 ENCODING 'UTF8' LOCALE 'C.UTF-8'"
  pg_migrate llm "$repo/llm/sql"
  # A fixed account: PostgreSQL trusts it by name. With DynamicUser= the name existed only while the service ran, and
  # useradd refuses a name that is in use, so the service stops first.
  if ! grep -q "^$LLM_HELPER_USER:" /etc/passwd; then
    systemctl stop llm-helper 2>/dev/null || true
    useradd -r -U -M -d /nonexistent -s /usr/sbin/nologin "$LLM_HELPER_USER"
  fi
  pg_allow_account llm llm_router "$router_user" homelab_llm scripts/17-llm.sh
  pg_allow_account llm llm_helper "$LLM_HELPER_USER" homelab_llm scripts/17-llm.sh
}

# llm_import_old_logs <repo>: the SQLite logs from before HL-18, once. Stops both services (the caller starts them again,
# also when this fails). A failed import leaves the old files where they are; the next run tries again.
llm_import_old_logs() {
  local repo=$1 router=$LLM_ROUTER_SQLITE helper=$LLM_HELPER_SQLITE work result=0
  [[ -e $router || -e $helper ]] || return 0
  systemctl stop llm-helper llm-router || return 1
  if [[ -e $router-journal || -e $helper-journal ]]; then
    echo "an old log has an unfinished write (-journal): nothing imported" >&2
    return 1
  fi
  work="$(mktemp -d)" || return 1
  _llm_import "$repo" "$work" "$router" "$helper" || result=1
  rm -rf "$work"
  [[ $result == 0 ]] || return 1
  _llm_keep_old_files "$router" "$helper"
}

_llm_import() { # as `postgres`, which owns the tables, on copies: it can't read the services' folders
  local work=$2 options=()
  cp "$1/llm/import_sqlite.py" "$work/" || return 1
  if [[ -e $3 ]]; then cp "$3" "$work/router.db" && options+=(--router "$work/router.db") || return 1; fi
  if [[ -e $4 ]]; then cp "$4" "$work/usage.db" && options+=(--helper "$work/usage.db") || return 1; fi
  chown -R postgres: "$work" || return 1
  as_postgres python3 -I "$work/import_sqlite.py" "${options[@]}"
}

_llm_keep_old_files() { # systemd-tmpfiles-clean.timer looks daily and removes them 30 days after this moment
  local file folder
  printf '%s\n' '# homelab (scripts/17-llm.sh): the LLM logs from before PostgreSQL (HL-18), removed after 30 days.' \
    "d $LLM_OLD_LOGS 0700 root root m:30d" > "$LLM_TMPFILES" || return 1
  systemd-tmpfiles --create "$LLM_TMPFILES" || return 1
  for file in "$@"; do
    [[ -e $file ]] || continue
    touch "$file" && mv "$file" "$LLM_OLD_LOGS/" || return 1
    # The services keep nothing on disk any more. Only an empty folder goes, and the link DynamicUser= made to it.
    folder="$(readlink -f "$(dirname "$file")")"
    if [[ -L $(dirname "$file") ]]; then unlink "$(dirname "$file")"; fi
    rmdir "$folder" 2>/dev/null || true
  done
  echo "old SQLite logs: in $LLM_OLD_LOGS until $(date -d '+30 days' +%F)"
}

# llm_check_logs <account of the router>
llm_check_logs() {
  pg_check_socket_only
  pg_check_access llm llm_router "$1"
  pg_check_access llm llm_helper "$LLM_HELPER_USER"
  _llm_append_only "$1" llm_router requests
  _llm_append_only "$1" llm_router feedback
  _llm_append_only "$LLM_HELPER_USER" llm_helper calls
}

_llm_append_only() { # _llm_append_only <account> <role> <table>
  local statement
  as_account "$1" psql -AtXq -v ON_ERROR_STOP=1 -U "$2" -c "SELECT count(*) FROM $3" llm >/dev/null \
    || { echo "$2 cannot read $3" >&2; return 1; }
  for statement in "UPDATE $3 SET caller = caller WHERE false" "DELETE FROM $3 WHERE false" "TRUNCATE $3"; do
    if as_account "$1" psql -AtXq -v ON_ERROR_STOP=1 -U "$2" -c "BEGIN" -c "$statement" -c "ROLLBACK" llm >/dev/null 2>&1; then
      echo "$2 may change $3: a log row must stay as it was written" >&2
      return 1
    fi
  done
}
