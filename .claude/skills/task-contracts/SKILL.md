---
name: task-contracts
description: "Provides/needs contracts between the planned tasks of a build (H-042): the format, how the planner's output is validated (after-links, retry once, then fail visibly), the read-main-first rule for chained tasks, and when the reviewer gives a red cross for a call to something not on main. Use for any task that touches the brief planner, the plan validation, the task prompt of a chained task, the brief reviewer or their tests."
---

# Task contracts: tasks wait for what they need

Written for brief H-042 (`homelab/briefs/H-042-tasks-wait-for-what-they-need.md` in the `product` repo). The brief is
the source, including its acceptance criteria; when this skill and it disagree, the brief wins. Facts it does not give
(file names, field names, limits) are open points: check the code and `docs/briefs.md`, or ask, do not invent them.

## Why
A task that uses something another task of the same build creates (an API, an event, a file) must start only after
that task's PR is merged, also across repos. Before this, only the planner model's optional `after` link decided it,
an `after` naming an unknown task was dropped silently, and a chained task was not told to read main.

## The format
Each planned task states what it **provides** and what it **needs**. An item is one of:
- an HTTP route (method and path)
- an SSE event
- a CLI command
- a shared file
- a config key

Each need is marked either "exists on main" or names the task of the plan that provides it.

## Validation of the planner's output
Code checks the plan; the model's word is not enough.
1. Link each need to its provider. If task B needs something task A provides, B gets an `after` link to A, also when
   the planner left it out and also when A and B are in different repos (for example A in homelab, B in kitt).
2. An `after` link to an unknown or a later task is an error, not something to drop.
3. A need with no provider in the plan that is not marked "exists on main" is an error.
4. A cycle (A waits for B, B waits for A) is an error.
5. On any error the planner runs once more, with the error in its input. If the second plan is still invalid, the
   build ends as failed and the build page shows the reason: which task, which link or need.

A chained brief task starts only when its predecessor's PR is merged (`docs/briefs.md`, the scheduler's
`waitsForPredecessor`). Check that a test covers it; add one if not.

## The rule for a chained task
A task that waits for another gets this in its prompt: read the code the earlier tasks merged on main before you
start; where main differs from the brief, follow main and say so in the PR description. Passing the earlier task's PR
link, contract or diff into the prompt is out of scope.

## The reviewer
The brief reviewer gives a red cross (with the usual one automatic round back) when a PR calls a route, event or
command that is not on main and is not provided by a task this task waits for. It gives a green check when the call
exists on main or comes from such a task.

## Tests
- Use a fake planner reply, not a real model.
- Cover: missing after-link added; same across repos; unknown or later `after` retries once; unmet need retries once;
  cycle retries once; a still-invalid retry fails the build with the reason.
- Reviewer: a fake diff for the red-cross case and one for the green-check case.

## Docs
Describe provides/needs, the automatic `after` links, the retry-then-fail rule and the reviewer check in
`docs/briefs.md` of homelab. Where kitt and homelab disagree on a route, take the smaller change per route and write
down in both repos' docs which side moved.
