---
paths:
  - "backend/**"
  - "bin/homelab-inbox-task"
  - "runner/**"
  - "config/inbox.conf"
  - "scripts/21-inbox.sh"
  - "scripts/27-backend.sh"
---

# Testing the Java inbox and the homelab page (F-021 to F-024, H-028)

- The inbox is the Spring Boot backend in `backend/` (the Python inbox was removed in H-028 X2). Test with
  `cd backend && ./mvnw verify`; the suite never calls the real Claude, `gh` or ntfy (`inbox.commands.deny`, fake
  `CommandRunner`). The Python tests in `tests/` cover the runner scripts, the read routes and the chat token of
  a running Java inbox (`test_inbox_contract.py`, skipped without `INBOX_CONTRACT_BASE_URL`; it arranges no state) and the other Python services.
- Job times are in `JOB_TIMEZONE`; the box runs on UTC.
- `--max-turns` of `claude -p` doesn't work; the inbox counts the turns itself.
- Logs per task or run: `/var/lib/homelab-inbox/logs/`.
- Page: take screenshots with Playwright (`python` is the Playwright venv). Style: dark and blue after the KITT skin,
  dark only; see `docs/dashboard.md`.
