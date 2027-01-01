# LLM router (H-012)

One place to send an LLM request. The caller says who it is and how hard the job is (the **tier**); the router
picks the backend from a table in `config/router.json`, enforces the timeout, handles failure, and logs every
request. Code: `llm/router.py` (service `llm-router`, port 8018), `llm/jobs.py` (the local model, the F-017 core),
`bin/llm-route` (CLI client). Installed by `scripts/17-llm.sh`.

## Backends

| Backend | What answers | Notes |
| --- | --- | --- |
| `local` | the F-017 model on this box (Ollama, `LLM_MODEL` in `config/llm.conf`) | free, slower on the laptop's 2 GB GPU, limited context |
| `claude` | the `claude` CLI: `claude -p --output-format json`, Pro subscription | shares the allowance with everything else |

**No Claude API key is used or stored anywhere.** The Claude backend only runs the CLI; the router removes
`ANTHROPIC_API_KEY` and `ANTHROPIC_AUTH_TOKEN` from the CLI's environment so it cannot fall back to API billing.
The CLI runs with `--tools ""` (no Bash, no file access) in an empty temp directory, so a prompt can only produce text.
The service runs as `ROUTER_USER` (`config/llm.conf`, default `claude`): the CLI must be logged in as that user.
Change the user there if the subscription login lives under another account.

## The tier table: `config/router.json`

```json
{
  "default_backend": "claude",
  "claude": {"command": "claude", "model": null, "extra_args": []},
  "tiers": {
    "easy": {"backend": "local",  "timeout": 120, "on_failure": "fail"},
    "hard": {"backend": "claude", "timeout": 300, "on_failure": "fail"}
  }
}
```

- Tier names are free (letters, digits, `. _ : -`); add, rename or remap them in this file only. The router
  re-reads the file when it changes, so no code change and no restart. A broken file makes requests fail with
  `bad_config` (and the service refuses to start on it), it never routes by guess.
- `backend`: `local` or `claude`.
- `timeout`: seconds per attempt (1 to 600). A request may pass its own `timeout`.
- `on_failure`: what happens when the backend fails or times out:
  - `fail` (default): the caller gets the error (HTTP status 4xx/5xx, `error.code` such as `timeout`,
    `ollama_unreachable`, `claude_error`, `invalid_output`). Nothing is retried.
  - `escalate`: the router tries the **other** backend once (local to claude, claude to local), again with the
    tier's timeout. A request the caller got wrong (`bad_request`) is never escalated; too long for the local
    context (`too_long`) is.
- `default_backend` (default `claude`) and the optional per-tier `baseline`: what a caller would have used
  without the router. Only used for "Claude runs avoided" (see "Usage log").
- `claude`: `command` (path of the CLI), optional `model`, optional `extra_args`.

Starting tiers: `easy` is local, `hard` is Claude, both `fail`. Escalating costs allowance silently, so it is
off until a tier is known to need it. Which jobs start on which tier is Chris's call; see "Declaring a tier".

## Declaring a tier

The caller decides; the router never classifies a prompt. It does not read the allowance up front: it learns that the
limit is reached from a refusal (see "Usage limit").

- `easy`: short, tolerant jobs a local 8B model does well: summaries, labelling, extracting fields, rewriting.
- `hard`: jobs where a worse answer matters: reasoning over many facts, code, anything written for Chris to rely on.
- Unsure? Start on `easy` with a caller name of its own and look at `llm-route usage` and the failures after a
  week; move it in the table or in the caller.
- Pick a stable, specific caller name per job (`nightly-digest`, `inbox:routing`, `session:claude`): the usage
  log is per caller and tier.

## Calling it

Reachable on loopback and the tailnet only: `http://homelab:8018` (ufw rule on `tailscale0` only, and the server
refuses clients outside loopback and `100.64.0.0/10`). No LAN port.

CLI (box, Windows; stdlib only; `caller` and `tier` are required):

```
echo "Summarise this log" | llm-route ask --caller nightly-digest --tier easy
llm-route ask --caller session:claude --tier hard --system "Answer briefly" question.txt
llm-route ask --caller x --tier easy --job extract --fields name,amount:number invoice.txt
llm-route ask --caller x --tier easy --json prompt.txt      # backend, outcome, tokens as JSON
llm-route tiers
llm-route usage --days 7
llm-route ask --caller x --tier easy --show-id q.txt        # request id on stderr
llm-route feedback 3f9a1c0b2d4e --note "wrong date"         # thumbs-down on that answer
```

Exit codes: 0 ok, 1 request failed, 2 wrong call (including an unknown tier), 3 router unreachable, 4 timeout.
An escalation prints `escalated from X to Y` on stderr.

HTTP:

```
POST /v1/route   {"caller": "nightly-digest", "tier": "easy", "prompt": "...",
                  "system": "...", "job": "summarize|extract", "messages": [...], "timeout": 60}
  200 {"request_id", "output", "caller", "tier", "backend", "outcome", "escalated_from", "duration_ms",
       "usage": {"prompt_tokens", "completion_tokens"}}
  4xx/5xx {"error": {"message", "code", "request_id"}}
POST /v1/feedback {"request_id": "3f9a1c0b2d4e", "note": "optional, up to 1000 characters"}
  200 {"ts", "request_id", "caller", "tier", "backend", "note"}   404 unknown_request, 400 no_answer
GET /v1/tiers     GET /v1/usage?days=7     GET /usage?days=7 (HTML page)     GET /health
GET /v1/limit             200 {"state", "reached", "known", "resets_at", "since", "source"}   (see "Usage limit")
POST /v1/limit/check      the same after one tiny Claude call, at most every 5 minutes
```

Every response, success or error, carries the request id (`request_id` in the body, header `X-Request-Id`), also
a request rejected as bad (that one is not logged, so it cannot get feedback). Pass the id on to whoever can judge
the answer, so they can thumbs-down it.

`prompt` or `messages` (chat format) is required. `job` reuses the F-017 prompts (`summarize`, `extract` with
`fields`/`labels`/`response_format`), on either backend; extract answers are validated against the schema.

Who calls it:

- **Scheduled jobs and apps on the box:** `llm-route` or a POST to `127.0.0.1:8018`.
- **Inbox tasks and Claude sessions:** the same CLI, as a tool call, with a caller such as `inbox:<id>` or
  `session`. Claude Code itself is not proxied through the router; a session asks the router for a sub-question.
- **Other tailnet devices:** `ROUTER_URL=http://homelab:8018 llm-route ...`.

## F-017 helper (shim)

The old entry points keep working, unchanged for callers: the `llm` CLI and `POST :8017/v1/chat/completions`. The
helper now forwards each chat to the router as a request with tier `easy` and the caller from `X-LLM-Caller` or
`user` (default `f017-legacy`; the `llm` CLI's default caller is now `f017-legacy` too). So the `easy` row of the
table also decides what the legacy callers get, including `on_failure`. The helper keeps its own `/usage` log
(per device, GPU share) for the dashboard (F-024). If the router is down the helper answers 503 `router_unreachable`.

## Usage log

Table `requests` in the PostgreSQL database `llm` (HL-18), **append-only**: the router's role `llm_router` may add and
read rows, not change or delete them. One row per request:

| Column | Meaning |
| --- | --- |
| `ts`, `caller`, `tier` | when, who, the tier asked for |
| `backend` | the backend that **actually** answered (or failed last) |
| `outcome` | `ok`: the tier's own backend answered; `escalated`: it failed and the other backend answered; `failed`: the caller got an error |
| `escalated_from` | the first backend, set when the request was escalated (also when the escalation failed too) |
| `error` | the errors of the attempts, empty on `ok` |
| `duration_ms` | the whole request, all attempts |
| `prompt_tokens`, `completion_tokens` | as the backend reports them; local from Ollama; Claude from the CLI's JSON `usage` (input plus cache tokens as prompt). `NULL` when not reported |

Bad requests (no caller, unknown tier, ...) are rejected with 400 before routing and are not logged.

### Where the log lives

| What | Value |
| --- | --- |
| Database | `llm`, on the box's one PostgreSQL server; unix socket only, no password. Made by `scripts/17-llm.sh` (`scripts/lib/llm-db.sh`, and `scripts/lib/postgres.sh`, which `scripts/28-inbox-db.sh` uses too) |
| Tables | `requests` and `feedback` (router), `calls` (helper, `docs/llm.md`), from the numbered files in `llm/sql/`. A file runs once; to change a table, add the next number |
| Roles | `llm_router` for the account `claude`, `llm_helper` for the account `llm-helper` (peer authentication, map `homelab_llm`). Each may `SELECT` and `INSERT` in its own tables, nothing else |
| Backup | `pg_dump: llm` in `config/backup.list`: `homelab-<date>.llm.dump` |

**When PostgreSQL is down** the router and the helper still answer; the row is lost. `GET /health` then has
`"log": {"ok": false, "lost": <rows since the start>, "error": "..."}`, the usage view gives 503 `log_unavailable`, and
`homelab-health` shows `WARN llm`.

**The old SQLite files.** On 2026-12-31 `router.db` and `usage.db` were copied to PostgreSQL, with equal row counts, and moved
to `/var/lib/homelab/llm-sqlite`. systemd-tmpfiles removes them there after 30 days. The importer is gone (HL-20); commit
`a7ff5c8` still has it (`llm/import_sqlite.py`). A backup made since then has these logs in its `.llm.dump`.

## Usage view and thumbs-down

`llm-route usage`, `GET /v1/usage` and the page `http://homelab:8018/usage?days=7` (phone-friendly; same tailnet-only
port as the router, so no new port or ufw rule) show: requests per caller and tier (with how many went local, to
Claude or failed), the share served locally, escalations, "Claude runs avoided" and the thumbs-down.

**Claude runs avoided** is an estimate, because the CLI reports no cost. A request counts as avoided when the local
backend answered it as the tier's own backend (`backend` local, `outcome` `ok`) **and** the tier's baseline is `claude`.
The baseline is what the caller would have used without the router: `default_backend` in `config/router.json`
(default `claude`), overridable per tier with `baseline`. Set a tier's `baseline` to `local` if its caller never
would have used Claude. Escalated requests do not count (Claude was tried first). Tiers that are no longer in the
table use the default.

**Thumbs-down:** `llm-route feedback <request id>` or `POST /v1/feedback` stores a row in the `feedback` table of
the same database with the request id and a copy of the request's caller, tier and backend (the backend that
answered, so after an escalation that is the second one) and an optional note. One per request; repeating it
changes nothing. A failed request has no answer and is refused (`no_answer`). The view groups them by caller, tier
and backend and lists the latest 20 with their request ids, so a pattern of local misses shows up in the tier table.
Requests logged before request ids existed have none and cannot be marked.

## Usage limit (HL-7)

The inbox backend is the one place that knows whether Chris's Claude usage limit is reached (`docs/inbox-backend.md`, "The
Claude usage limit"). The router keeps nothing itself (`llm/claude_limit.py`):

- **It reports.** After every `claude` run it tells the backend that Claude answered, or sends the output of the failed run.
  The backend decides whether that output says "usage limit". If so, the request fails with HTTP 429, `error.code`
  `claude_limit`; any other failure keeps its own error.
- **`GET /v1/limit`** passes the backend's answer on and costs nothing. When the backend cannot be asked it gives
  `{"state": "unknown", "reached": null, ...}`, never "not reached".
- **`POST /v1/limit/check`** first makes one tiny `claude -p` call, at most every 5 minutes, and then answers the same.
- **Only the subscription.** The CLI runs without `ANTHROPIC_API_KEY` and `ANTHROPIC_AUTH_TOKEN`, as everywhere in the
  router; the check uses the same function.

A request never fails because the backend is down: the report is then lost, and the next Claude run says it again.

## Tests

`python3 -m unittest discover -s tests` (part of `scripts/ci.sh`): `tests/test_llm_router.py` uses fake backends,
a fake `claude` script and a fake Ollama; nothing real is called. `tests/test_claude_limit.py` covers the usage limit
against a fake backend: what is reported, `GET /v1/limit`, and the check, which runs without an API key.

## Install and check

`sudo bash /var/lib/homelab/repo/scripts/17-llm.sh` installs the service, the ufw rule and the client, then
checks `/health` and runs one `easy` request. Check by hand: `llm-route tiers`, and
`ss -Htln 'sport = :8018'` (it must be reachable via the tailnet only: the exposure checker).
