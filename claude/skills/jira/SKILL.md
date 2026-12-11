---
name: jira
description: Read, add and edit Chris's Jira Cloud issues, epics and sprints through the REST API with the bundled jira.py helper. Use when Chris asks to add, change, move, comment on or look up Jira tickets or sprints, or to put a project spec's milestones and criteria into Jira (for example the Lap Journal Lab spec after it changed). Not for GitHub issues.
---

# Jira tickets

Installed for every session of `claude` from `claude/skills/jira/` in the homelab repo. The helper is
`~/.claude/skills/jira/jira.py` (Python standard library only); run it as `python3 -I ~/.claude/skills/jira/jira.py
<command>`. Below, `jira` stands for that command.

## Credentials

- `~/.config/jira/env`: `JIRA_SITE=https://<site>.atlassian.net`, `JIRA_EMAIL=...`, optional `JIRA_PROJECT`
  (default `SCRUM`) and `JIRA_BOARD` (default `1`). `~/.config/jira/token`: the API token, mode 600.
- Never print, echo, log or copy the token (no `cat` of the token file, no `curl -v`), and never put it or the email
  in a repo, PR, page, memory or second-brain note. The helper reads both itself.
- Missing files or HTTP 401: stop and tell Chris; he installs a new token himself with
  `read -rsp 'Jira API token: ' T && printf '%s' "$T" > ~/.config/jira/token; unset T`. Do not ask him to paste it in
  chat.
- These files live in the `claude` user's home: sessions of `claude` (kitt's lookup run included) can use them; the
  kitt app itself cannot (it runs as its own user with `ProtectHome=yes`).

## Commands

| Command | What it does |
|---|---|
| `jira whoami` | Check the login. Run it first. |
| `jira search 'project = SCRUM AND labels = lap-journal ORDER BY key'` | List issues: key, type, status, parent, summary. |
| `jira get SCRUM-96` | One issue: labels, sprint, description as text, possible transitions. |
| `jira create --type Task --summary "..." --parent SCRUM-87 --label lap-journal --desc "..." [--sprint 13]` | New issue. Types: Epic, Task, Story, Subtask. |
| `jira edit SCRUM-96 [--summary ..] [--desc ..] [--parent ..] [--add-label ..] [--remove-label ..] [--sprint ..]` | Change an issue. `--desc` replaces the whole description. |
| `jira transition SCRUM-96 Done` | Move to a status (To Do, In Progress, In Review, Done). |
| `jira comment SCRUM-96 "..."` | Add a comment. |
| `jira sprints [--all]` | Sprints of the board with id, state and issue count. |
| `jira sprint-create "Name" [--goal ..]` / `jira sprint-add 13 SCRUM-1 SCRUM-2` | New future sprint / move issues into a sprint. |
| `jira sync-spec <SPEC.md> [--dry-run] [--label lap-journal]` | Add what a spec has and Jira lacks (below). |

Descriptions are plain text: a blank line starts a paragraph, `` `x` `` becomes code, lines starting with `- ` become
a bullet list. The helper turns that into Jira's document format.

## Rules

- Do only what Chris asked. Ask before you delete an issue, close or start a sprint, or move an issue that is in an
  active sprint: those change his running work. The helper has no delete command on purpose.
- Before creating, search first so you don't make duplicates (`sync-spec` does this itself).
- Leave issues that are not yours alone: in SCRUM, SCRUM-1 to SCRUM-4 and the sprints "SCRUM Sprint 0" and
  "SCRUM Sprint 1" are Chris's own placeholders.
- Report what you created or changed with the issue keys, and what you left for Chris to review.

## Lap Journal Lab conventions (project SCRUM, board 1)

Spec: `/home/claude/learning-project/SPEC.md` (milestones in section 4). The backlog mirrors it:

- Label `lap-journal` on every issue. One Epic per milestone, titled `M<n>: <title>`, plus `Setup: tools, repo and
  sample data` (SCRUM-5).
- One Task per criterion (`- [ ]` line) under its milestone's epic. The title is the criterion without backticks,
  cut at about 150 characters; the description holds the full criterion and its source. A ❔ criterion (only Chris
  can check) also gets the label `chris-only`, and its title starts with `Chris checks:` when the marker led the line.
- One future sprint per milestone, named `Lap Journal M<n> (week <n>)`, with that milestone's tasks. Sprints have no
  dates; Chris starts each one himself.

**When the spec changed** (a milestone or criteria added): run `jira sync-spec /home/claude/learning-project/SPEC.md
--dry-run`, show Chris the plan if it is more than a few issues or anything is unclear, then run it without
`--dry-run`. It creates missing epics, tasks and sprints, adds new tasks to their milestone's sprint (not if that
sprint is active, unless `--allow-active` after Chris agrees), and never changes or deletes existing issues. Its
`review:` lines are tasks whose criterion text changed or disappeared: fix each with `jira edit` (reworded) or ask
Chris (removed). A rerun right after must print "Jira already has every milestone and criterion of the spec."
Then update the spec's status line and section 6, step 8, if they say Jira is behind.

## API notes, if you go beyond the helper

- Jira Cloud REST v3 with basic auth (email and token). Search is `GET /rest/api/3/search/jql` with `nextPageToken`
  paging; the old `/rest/api/3/search` is gone.
- v3 descriptions and comments must be Atlassian Document Format (JSON), not plain text or Markdown.
- SCRUM is a team-managed project: an issue's epic is its `parent` field (no "Epic Link" field).
- Sprints are in the Agile API: `/rest/agile/1.0/board/{board}/sprint`, `POST /rest/agile/1.0/sprint/{id}/issue` with
  at most 50 keys per call. The sprint field of an issue is `customfield_10020`.
