# Briefs: design, build, review (H-001)

From an idea to merged PRs without writing tickets or prompts yourself. The brief is
`homelab/briefs/H-001-designer-and-product-repo.md` in the private repo `chrisfaber95/product`.

```
you ──interview──> designer (~/dev/product) ──PR, merged by the designer──> product repo: status draft
                                                                                   │
homelab page, tab Briefs: read it, Approve & build (or ... without me) ──> status approved
                                                                                   │
                                     planner (no tools) <──────────────────────────┘ splits the brief into 1..PLAN_MAX_TASKS inbox tasks
                                       │
               inbox task per repo ──> PR ──> brief reviewer ──miss──> one automatic rework round ──> PR updated
                                                    └── pass (or after the rework) ──> notification to you
                                                    └── build without me: all criteria met + CI green ──> the inbox merges
               all tasks merged ──> PR in the product repo: status handed-off, PRs on the roadmap
```

## 1. Design

On the box, as `claude`: `cd ~/dev/product && claude`. The repo's `CLAUDE.md` and `.claude/` make that session the
designer: it reads the project's vision, roadmap and briefs and the second brain, asks two or three multiple-choice
rounds, and writes a brief with testable acceptance criteria. For questions about the code it asks the `feasibility`
subagent, which answers from the code map. When you're done, it opens a PR `brief/H-NNN` with `status: draft` and
merges it itself (since 2026-10-30). **Approving happens on the page** (section 2), not by merging. Projects: `homelab`, `claude-dashboard`, `visual-shopping` (one folder each). New ids are `H-NNN`; `F-NNN`
came from team-hq and keep their ids.

**Build kit** (skills and agents for the build). Before the brief is written, the designer asks one more round: which
skills and agents the build should have, from Chris's own marketplace (`chrisfaber95/claude-agent-skill-builder`),
Anthropic's skills and plugins (`anthropics/skills`, `anthropics/claude-plugins-official`), and one or two skills it
writes for this brief. For a new project it also asks the repo name and private or public. The choices go into the
brief as a `build:` block (`new_repo`, `visibility`, `kit`). After merging the brief, its `build-setup` subagent
creates a new repo if needed and opens a PR `setup/H-NNN` in each repo of the brief. That PR only adds `CLAUDE.md`,
`.claude/kit.md`, `.claude/agents/*.md` and `.claude/skills/<name>/`, each copied from a source pinned to a commit.
Nobody merges it by hand: the build does (section 2).

## 2. Build

Tab **Briefs** on the homelab page (`/briefs`) lists the briefs on `main` of `PRODUCT_REPO`: **To approve** (`draft`),
**Approved**, and **Needs design** (no buttons; that needs another designer session). Click an id to read the brief.

- **Approve & build** on a draft commits `status: approved` to the brief on `main` (the commit says it was approved on
  the page, by which device) and starts a build: a task with the pseudo-repo `brief`. On an approved brief the
  button is just **Build**.
- **Approve & build without me** does the same, as a build without you (below).
- **Park** commits `status: parked`; the brief leaves the page.

When the build starts, the inbox first adds a new project's repo (`build.new_repo`, only under `OWNER_GITHUB`) to its
own repo list (`new-repos.json` in its data folder, next to `config/repos.conf`). Then it merges each open setup PR
(`setup/<id>`) of the brief's repos: approving the brief approves that PR. A setup PR that changes anything other than
`CLAUDE.md` and `.claude/` agents, skills and `kit.md`, or that comes from a fork, stops the build with a notification.
Deploying a new project on the box still takes a line in `config/repos.conf` (and a unit or compose file).

Nothing starts without one of those buttons.

**A brief that changes during a build** doesn't reach that build: the planner reads the brief once, and the setup PRs
are merged when the build starts. So a designer session that edits the brief or its `build.kit` while the build runs
changes nothing in it (and its new setup PR stays open). Want those changes built: cancel the build, then start it
again, which plans the brief as it then stands on main.

**Cancel and start again**: Cancel on the build stops it and the tasks under it (a build itself has no Retry button;
its tasks do). As soon as nothing of a build is left - it was cancelled or failed, or every task was cancelled,
failed, refused, stopped at the limit or had its PR closed - the brief gets its Build button back on the Briefs tab,
and the build's own page links to the brief. Setup PRs that the cancelled build already merged stay merged: the build
kit is in the repo and a new build doesn't add it twice.

- The **planner** is Claude without tools, on `PLAN_MODEL` (Claude Opus 5.5; `FALLBACK_MODEL` in
  `config/inbox.conf` is empty). It gets the brief and the
  profiles of the brief's `repos` (only those in `config/repos.conf` plus `homelab`) and returns up to
  `PLAN_MAX_TASKS` tasks, each with its own acceptance criteria and optionally `after`. A brief that needs more
  sets `max_tasks: N` in its frontmatter (`max_tasks: 0`: no limit), as the inbox migration briefs do. Each task gets a
  short `title` (at most 70 characters): the first line of its text, so its name on the page and in its PR title. A
  task without one gets the first line of its text (after H-030, where every text began with the same reference to
  the brief and every task had the same name). Criteria only you can check
  (hardware, a browser check) are listed on the build as "Needs you". If the brief is unclear, it asks one question
  on the page, like any inbox task. Tasks don't overlap: no two change the same file unless one comes `after` the
  other, and a change's docs go in the task that makes it (after H-029, where one task also did the docs task's work).
- **CI first**: each repo's profile says whether its main has a GitHub Actions workflow. A repo without one (a new
  project always) gets CI in its first task, usually the scaffold: a workflow that runs lint, typecheck, tests and
  build on every pull request, with that as one of the task's criteria. The repo's other tasks come `after` it, so
  their PRs are checked by CI and 🧪 criteria don't have to wait for you. That first task is reviewed like any other.
- Each task is a normal inbox task: same queue, limits, auto mode and PR. It gets the full brief as context only, plus
  a list of the build's other tasks (repo and first sentence) and the instruction to leave their work to them and say
  so if it can't do without it. Its PR shows only the task and criteria (the product repo is private, the target repo
  may be public).
- A task with `after` starts only when its predecessor's PR is **merged**, so it builds on that code. If the
  predecessor fails, stops at a limit, is refused or cancelled, or its PR is closed, the task stays queued and doesn't
  start until the predecessor is retried and its PR merged, you merge that PR anyway, or you mark the predecessor as
  fine (`docs/inbox.md`). The scheduler checks this itself (`Scheduler.waitsForPredecessor`).
  `SchedulerTest.aBriefTaskAlsoWaitsForTheMergeOfItsPredecessorsPr` covers it: an open PR keeps the task queued, the
  merge starts it.
- **Provides and needs (H-042)**: besides `after`, each planned task lists what it `provides` and what it `needs`. An
  item is an HTTP route with its method (`GET /api/x`), an SSE event (`sse: name`), a CLI command (`cli: ...`), a
  shared file (`file: path`) or a config key (`config: key`). A need is `{"item": ..., "from": ...}`, where `from` is
  `main` (it exists on main already) or the id of the task of the plan that provides it; without `from`, the inbox
  looks for a task that provides the same item.
- **Automatic `after` links**: `BriefParsing.validatePlan` checks every plan before a task is made. When task B needs
  something task A provides, B gets an `after` link to A even if the planner left it out, also when A and B are in
  different repos (A in homelab, B in kitt). A task waits for one task, so a task with several providers needs those
  providers to wait for each other (the validation chains them where they have no link yet).
- **Invalid plans, retry once, then fail**: these are errors, not things to drop: an `after` link to an unknown or a
  later task, a need with no provider in the plan that is not marked `main`, a need from a later task, and a cycle
  (A waits for B, B waits for A). The planner then runs once more with the error added to its prompt. If the second
  plan is invalid too, the build ends as failed and its note, shown on the build page, names the task and the link
  or need. The build page shows nothing else of provides, needs or the chain.
- **Chained tasks read main first**: a task with an `after` link gets one more rule in its prompt (`RoundFlow.READ_MAIN_FIRST`):
  read the code the earlier tasks merged on main before you start; where main differs from the brief, follow main and
  say so in the PR description. A task without `after` doesn't get it. Only the rule is added: not the earlier task's
  PR link, contract or diff. `RoundFlowPromptTest` covers both cases.

- **The reviewer checks calls (H-042)**: the task text carries the task's contract ("Contract of this task:", one
  `Provides:` / `Needs: ... [on main | provided by task ...]` line per item). The brief reviewer gets the diff and what
  the tasks in the task's `after` chain provide (`BriefRounds.chainProvides`), and lists every route, SSE event or
  command the PR calls without creating it, each marked `main`, `chain` or `missing`. A call marked `missing` (not on
  main and not provided by a task this one waits for) becomes a ❌ on the row "Calls only routes, events and commands
  that are on main or provided by a task this one waits for", and goes through the usual one automatic round back
  (`REVIEW_REWORK_ROUNDS`, see Review). Calls on main or from the chain give a ✅ on that row; a PR with no such calls
  gets no row. Tests: `BriefsTest.aCallToAMissingRouteThatNoEarlierTaskProvidesIsAMiss` and
  `aCallToARouteOnMainOrFromAnEarlierTaskIsFine` (fake diff and fake reviewer reply).

## 3. Review

After every push of a brief task, the **brief reviewer** (Claude without tools, on `REVIEW_MODEL`: Opus 5.5, like the
planner) reads the task's criteria and the PR's
diff (up to `REVIEW_MAX_DIFF` characters) and comments on the PR with ✅/❌/❔ per criterion. The diff leaves out
lockfiles, generated files and fixture data (it lists their names), and puts code, tests and config before docs, so a
large scaffold PR is still reviewed on its code.

- Working agreement (all projects): every criterion is separately checkable and tickable, and a task counts as done
  only when each one has been checked, with the result per criterion visible (the reviewer's ✅/❌/❔ list, the PR
  description). A brief therefore writes one criterion per checkbox. In a "build without me" brief, the criteria only
  Chris can check come last. The rule is in `claude/CLAUDE.md`, which
  `scripts/18-claude.sh` installs for every session.
- A ❌ in the first review sends the task back once (`REVIEW_REWORK_ROUNDS`) before you hear about it.
- After that, or when everything passes, you get the notification with the verdict. The verdict is also on the task
  page. Your own PR comments send the task back as always; the reviewer checks every new push again but sends it back
  automatically only once.
- The reviewer also lists changes outside the task (serving none of its criteria, e.g. another task's work) under
  "⚠️ Outside this task" in its comment and in the verdict. That is a note, not a ❌: it never sends the task back and
  doesn't stop a "build without me" merge.
- It also lists new code that breaks the structure rule of `claude/CLAUDE.md` under "📐 Structure" (HL-14), a note as
  well. File sizes are not up to the reviewer: `scripts/check-file-sizes.py` fails CI on those.
- The reviewer's comments carry `<!-- homelab-inbox review -->` and never trigger a round themselves.

## Build without me

A build started with **… without me** carries that mode; its page says so and has **Stop: I merge the rest myself**,
which turns it into a normal build from then on.

- The inbox merges a task PR itself (`merge`, as its own token) when the last brief review found **every** criterion
  met and CI on the PR's head commit is green, or the repo has no CI. CI that hasn't finished after 30 minutes waits
  for you. Your own PR comments still send the task back first. If GitHub refuses to show the CI status (a token
  without the permissions in `docs/inbox.md`), you get one notification and the inbox keeps trying on every poll.
  With a fine-grained token GitHub never shows check runs (403, whatever the permissions), so the inbox then reads
  the commit's GitHub Actions runs instead (Actions: read-only). Checks of other apps (GitGuardian, for example) are
  not seen that way: only a classic token with `repo` makes them count.
- **Red CI repairs itself** (FT-3, `CiRepair`): the task goes back to its own session with the failed jobs and the end
  of their log (secrets hidden by `SecretMask`), at most `CI_REPAIR_ROUNDS` (2) times per PR and never twice for the same
  commit. Then the PR waits for you, with what failed and what the task did in each round. While your Claude limit is
  reached no round starts; the next poll after the reset does. A **cancelled** run, or one that failed on a download, is
  started again once instead, which is no round. If GitHub refuses that (the token needs Actions: write) you hear it.
- Verdicts: ✅ met, ❌ missed, 🧪 only running it shows (tests, lint, typecheck, build pass): CI decides, so the PR
  waits for you if the repo has no CI; ❔ can't be judged from the diff (behaviour on the box, in a browser): counts
  as not met, the notification names it.
- Merged: a notification with the PR, so you can revert. A task with `after` then starts by itself.
- **Still waits for you**, with the usual notification: a task on **homelab** (a merge there runs root scripts), a
  missed or unclear criterion after the automatic rework round, CI still red after the repair rounds, a merge GitHub refuses, a conflict with main
  that is still there after `CONFLICT_ROUNDS` automatic rounds (see `docs/inbox.md`). The other tasks of the build
  carry on.
- **One merge at a time per repo**: per GitHub poll the inbox merges at most one PR per repo, and only once GitHub has
  checked it against the current main. The next PR follows in a later poll.
- When all tasks are merged, the inbox merges the **handoff** PR too, unless the build has criteria only you can
  check ("Needs you"): then that PR waits for you.

## 4. Handoff

When all tasks of a build are merged, the inbox opens a PR in the product repo (`handoff/<id>`) that sets the brief to
`status: handed-off` and adds the PRs to its roadmap line. Merge it to close the brief.

## Settings (`config/inbox.conf`)

`PRODUCT_REPO`, `PLAN_MAX_TASKS`, `REVIEW_REWORK_ROUNDS`, `REVIEW_MAX_DIFF`. The inbox's GitHub token covers all
repositories, so it can read the product repo and open the handoff PR; the product repo must stay private.
