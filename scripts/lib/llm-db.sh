# shellcheck shell=bash
# The PostgreSQL database `llm` for scripts/17-llm.sh: the logs of the LLM router and the LLM helper (HL-18). Needs
# scripts/lib/postgres.sh. The tables are in llm/sql/. Each service has its own account and role, and a role may only
# add and read log rows.
LLM_HELPER_USER=llm-helper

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
