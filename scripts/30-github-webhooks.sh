#!/usr/bin/env bash
# homelab: H-030, creates or updates the GitHub webhook on every repo in config/repos.conf (docs/projects.md, docs/webhook.md).
# Each hook: URL = https://<this node>.ts.net/github-webhook (the Funnel path of changes/0014), content type JSON, the shared
# secret of /etc/homelab/webhook-secret, events push + workflow_run (what the receiver accepts), active, SSL verification on.
# Idempotent: it reads the repo's hooks first and only creates or patches when URL, events, content type, active or SSL differ,
# so a second run changes nothing. GitHub never returns a secret, so a changed secret is noticed through a sha256 of it kept
# in /var/lib/homelab/github-webhooks.state (root, 0600); the secret itself is never printed, logged or put in a command line.
# Needs a token with Webhooks: Read and write on these repos (NOT the read-only deploy token): /etc/homelab/github-webhook-token
# (root, 0600; first line; override with GITHUB_WEBHOOK_TOKEN_FILE). Missing token or a GitHub refusal fails the run.
# Settings from the environment (tests): WEBHOOK_URL, GITHUB_API, WEBHOOK_SECRET_FILE, REPOS_CONF, STATE_FILE.
# Run as: sudo bash /var/lib/homelab/repo/scripts/30-github-webhooks.sh
# homelab-rerun: root scripts/30-github-webhooks.sh config/repos.conf
set -euo pipefail
[[ $EUID -eq 0 || -n ${WEBHOOK_TEST:-} ]] || { echo "run as root" >&2; exit 1; }

REPO="$(dirname "$(dirname "$(readlink -f "$0")")")"
API=${GITHUB_API:-https://api.github.com}
SECRET_FILE=${WEBHOOK_SECRET_FILE:-/etc/homelab/webhook-secret}
TOKEN_FILE=${GITHUB_WEBHOOK_TOKEN_FILE:-/etc/homelab/github-webhook-token}
CONF=${REPOS_CONF:-$REPO/config/repos.conf}
STATE=${STATE_FILE:-/var/lib/homelab/github-webhooks.state}
EVENTS='["push","workflow_run"]'

[[ -s $SECRET_FILE ]] || { echo "$SECRET_FILE is missing: run changes/0013-webhook-secret first." >&2; exit 1; }
[[ -s $TOKEN_FILE ]] || { echo "$TOKEN_FILE is missing: put a fine-grained token with Webhooks: Read and write there (docs/projects.md)." >&2; exit 1; }

url=${WEBHOOK_URL:-}
if [[ -z $url ]]; then
  dns=$(tailscale status --json | jq -r '.Self.DNSName // empty' | sed 's/\.$//')
  [[ -n $dns ]] || { echo "Could not determine this node's tailnet name." >&2; exit 1; }
  url=https://$dns/github-webhook
fi

work=$(umask 077 && mktemp -d)
trap 'rm -rf "$work"' EXIT
# The token goes to curl through a config file, never through the command line.
( umask 077; printf 'header = "Authorization: Bearer %s"\n' "$(head -n1 "$TOKEN_FILE" | tr -d '[:space:]')" > "$work/curl.cfg" )
gh() { # gh METHOD PATH [datafile]: prints the body, fails on HTTP >= 400
  local method=$1 path=$2 data=${3:-} args=()
  [[ -n $data ]] && args=(--data "@$data")
  curl -sS --fail-with-body -X "$method" -K "$work/curl.cfg" \
    -H 'Accept: application/vnd.github+json' -H 'X-GitHub-Api-Version: 2022-11-28' \
    "${args[@]}" "$API$path"
}

secret_hash=$(sha256sum "$SECRET_FILE" | cut -d' ' -f1)
secret_same=0
[[ -f $STATE && $(cat "$STATE") == "$secret_hash" ]] && secret_same=1

# The wanted hook as JSON; the secret is read into jq from the file and ends up only in a 0600 temp file.
jq -n --arg url "$url" --rawfile secret "$SECRET_FILE" --argjson events "$EVENTS" \
  '{name:"web", active:true, events:$events,
    config:{url:$url, content_type:"json", secret:($secret|rtrimstr("\n")), insecure_ssl:"0"}}' > "$work/create.json"
jq 'del(.name)' "$work/create.json" > "$work/patch.json"
jq 'del(.config.secret)' "$work/patch.json" > "$work/patch-nosecret.json"

fail=0
while read -r full; do
  if ! hooks=$(gh GET "/repos/$full/hooks?per_page=100"); then
    echo "FAIL $full: cannot list hooks (token needs Webhooks: Read and write on this repo)" >&2; fail=1; continue
  fi
  # Our hook = the one with our URL. Equal when events (as a set), content type, active and ssl all match.
  id=$(jq -r --arg u "$url" '[.[] | select(.config.url == $u)][0].id // empty' <<<"$hooks")
  if [[ -z $id ]]; then
    gh POST "/repos/$full/hooks" "$work/create.json" >/dev/null || { echo "FAIL $full: create" >&2; fail=1; continue; }
    echo "created  $full"
    continue
  fi
  same=$(jq -r --arg u "$url" --argjson ev "$EVENTS" '
    [.[] | select(.config.url == $u)][0]
    | (.active == true) and ((.events | sort) == ($ev | sort)) and (.config.content_type == "json")
      and ((.config.insecure_ssl // "0") == "0")' <<<"$hooks")
  if [[ $same == true && $secret_same == 1 ]]; then
    echo "ok       $full (unchanged)"
    continue
  fi
  gh PATCH "/repos/$full/hooks/$id" "$work/patch.json" >/dev/null || { echo "FAIL $full: update" >&2; fail=1; continue; }
  echo "updated  $full"
done < <(awk '{sub(/#.*/,"")} NF==3 {print $2}' "$CONF" | sort -fu)

(( fail == 0 )) || { echo "Some repos failed; the secret state is not recorded, so the next run retries them all." >&2; exit 1; }
if (( ! secret_same )); then
  install -d -m 755 "$(dirname "$STATE")"
  ( umask 077; printf '%s\n' "$secret_hash" > "$STATE" )
fi
echo "ok: webhooks set on all repos of $(basename "$CONF") for $url"
