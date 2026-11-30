# GitHub webhook receiver (H-030)

A small service that turns a GitHub webhook into a **hint** for `homelab-deploy`. It is not the inbox and not the
homelab page. Tailscale Funnel points at it for exactly one path (`changes/0014-webhook-funnel`); that path is the one written
exception to the network rule (`CLAUDE.md`, `docs/projects.md`).

| | |
|---|---|
| Code | `bin/homelab-webhook` (Python stdlib), tests `tests/test_webhook.py` (run by `scripts/ci.sh`) |
| Install | `scripts/29-webhook.sh` (account, program, unit) |
| Unit | `systemd/homelab-webhook.service` (`homelab-webhook.service`) |
| Account | `homelab-webhook` (system user, no login, no home) |
| Listens on | `127.0.0.1:8140` only (no ufw rule needed; settings are `Environment=` lines in the unit) |
| Path | `POST /github-webhook`; every other path or method gets an empty 404 |
| Secret | `/etc/homelab/webhook-secret`, mode 0600, owner `homelab-webhook`. Written once by `changes/0013-webhook-secret` (an existing secret is never overwritten, the value is never printed), never in a repo. The unit does not start the program without it, and the secret is never logged. |

## What it does

1. Refuses a body over 256 KiB (413) from the `Content-Length` header, before reading it.
2. Verifies `X-Hub-Signature-256` (HMAC-SHA256 of the raw body with the secret, constant-time compare). Missing or
   wrong: 401, nothing else happens.
3. Accepts only the events `ping` (answered, no hint), `push` (repos without CI) and `workflow_run` (repos with CI).
   Any other event: 400.
4. Takes **only** `repository.full_name` from the payload and looks it up in `config/repos.conf` (the deploy clone's
   copy). Unknown repo: 200 "ignored", nothing changes. Known: runs `homelab-deploy hint <name>` for every entry with
   that repository (202). Never a commit, branch or CI result from the payload: the deploy loop asks GitHub for the
   current `main` commit and its CI itself (`docs/projects.md`), so a hint on a `push` before CI finished just finds
   the commit waiting, and the `workflow_run` event after it finds it green and deploys.

The hint is a file in `/srv/homelab/state/_hints/` that the deploy loop notices within a second, so the deploy follows
the CI run's completion well inside 60 s.

## Order and Funnel

1. `scripts/29-webhook.sh` (account, program, unit), 2. `changes/0013-webhook-secret` (secret, starts the receiver),
3. `changes/0014-webhook-funnel` (Funnel on 443, path `/github-webhook` only; refuses unless the receiver runs and
nothing else is served or funneled). Chris must first allow Funnel for this node in the Tailscale admin console.
Anything under `/github-webhook/...` is forwarded too, but the receiver answers only exactly `POST /github-webhook`
and gives an empty 404 for the rest. Switch off: `changes/0014-webhook-funnel/revert.sh`.

## How the secret was meant to be written (done by `changes/0013-webhook-secret`)

```
install -m 600 -o homelab-webhook -g homelab-webhook /dev/stdin /etc/homelab/webhook-secret   # the account exists after scripts/29-webhook.sh
systemctl restart homelab-webhook.service
```

`scripts/30-github-webhooks.sh` sets the hooks on GitHub for every repo in `config/repos.conf` (`docs/projects.md`). Settings it applies: content type `application/json`, the same secret, events `push` and `workflow_run`.
