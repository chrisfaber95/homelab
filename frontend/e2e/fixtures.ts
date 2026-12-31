// Fixed API answers for the visual tests, one per endpoint the pages call. Times are relative to NOW, which the tests
// also pin as the browser clock, so every run renders the same text.
export const NOW = "2026-11-27T10:00:00+01:00";
const at = (hours: number): string => new Date(Date.parse(NOW) + hours * 3_600_000).toISOString();

const taskRow = (id: number, status: string, statusText: string, what: string, extra: object = {}): object => ({
  id, label: `inbox #${id}`, status, status_text: statusText, what, repo: "homelab", source: "inbox",
  created: at(-30 - id), ended: status === "running" || status === "queued" ? null : at(-29 - id),
  pr_url: status === "done" ? `https://github.com/example/homelab/pull/${id}` : null,
  pr_number: status === "done" ? id : null, ...extra,
});

const tasks = {
  timezone: "Europe/Amsterdam", repos: ["homelab", "f1-dashboard", "kitt"], auto: "auto", refresh: false,
  queue: [taskRow(274, "running", "running", "Add a visual regression baseline"), taskRow(275, "queued", "queued", "Update the docs")],
  history: [taskRow(273, "done", "done", "Fix the overview width"), taskRow(272, "failed", "failed", "Move the styles"),
    taskRow(271, "waiting", "waiting for you", "Which port should it use?")],
};

const taskDetail = {
  ...taskRow(270, "running", "running", "Build H-029: the styles as SCSS in the frontend"),
  timezone: "Europe/Amsterdam", text: "Build brief H-029.\nMove the stylesheet into frontend/ as SCSS.", question: null, answer: null,
  parent: null, reason: null, after_task: null, brief: "H-029", handoff: "https://github.com/example/homelab/pull/270",
  criteria: ["Every page tab looks the same", "No 404 for a stylesheet or font", "CI is green"],
  review: "The plan covers every criterion.", reviews: 1, unattended: true, without_me: "The inbox merges the PRs itself.",
  is_build: true, build_left_nothing: false, children: [taskRow(271, "done", "done", "Baseline"), taskRow(272, "queued", "queued", "Move")],
  summary: "Planned two tasks.", summary_title: "Summary", note: null, turns: 12, rounds: 2, model: "claude-sonnet-5-5",
  max_turns: 40, max_minutes: 30, accepted: false, blocked_by: null, retry_label: "Continue", retry_hint: "Optional: what to change",
  accept_pr_unmerged: false, actions: { answer: false, cancel: true, retry: true, accept: false, attended: true }, refresh: false,
  log: { lines: [], next: 0, done: true },
};

const brief = (id: string, title: string, status: string, actions: string[], build: object | null = null): object => ({
  id, title, status, priority: "should", repos: ["homelab"], project: "homelab", path: `homelab/${id}.md`, build, actions,
});

const homeState = {
  reachable: true, lights_on: 1, unavailable: [], home_control: true,
  items: [{ id: "light.desk", name: "Desk", kind: "light", area: "Office", card: true, state: "on", available: true, on: true }],
};

const overview = {
  status: { sentence: "All fine, one task is running.", class: "ok", at: NOW, timezone: "Europe/Amsterdam", activity: "Claude is working on inbox #274" },
  live: {
    queued: 1,
    items: [{ key: "t274", title: "inbox #274", what: "Add a visual regression baseline", repo: "homelab", model: "claude-sonnet-5-5",
      url: "/task/274", cancel: "/task/274/cancel", started: at(-0.4) }],
  },
  timeline: {
    now_x: 85.7, ticks: [{ x: 0, label: "Mon", day: true }, { x: 28, label: "Wed", day: true }, { x: 57, label: "Fri", day: true }, { x: 85.7, label: "now", day: false }],
    lanes: [
      { name: "morning-news", state: "active", model: "local", when: "every day 07:00",
        marks: [{ x: 10, status: "ok", link: "/run/1", label: "succeeded" }, { x: 40, status: "failed", link: "/run/2", label: "failed" }, { x: 95, status: "plan", link: "/job/morning-news", label: "planned" }] },
      { name: "repo-watch", state: "paused", model: "claude", when: "elk uur", marks: [{ x: 20, status: "pr", link: "/run/3", label: "PR" }] },
    ],
  },
  changes: [
    { ok: true, text: "service restart homelab-app-kitt", at: at(-5), user: "inbox-runner", reason: "inbox task 270: restart" },
    { ok: false, text: "package install ffmpeg", at: at(-50), user: "inbox-runner", reason: "inbox task 262: video" },
  ],
  services: [
    { name: "homelab-inbox", address: "http://homelab.tail4eb878.ts.net:8105", note: "this page" },
    { name: "llm-helper", address: "127.0.0.1:8017", note: "OpenAI API" },
  ],
  forge_link: "http://homelab:8120",
  kitt_memory: { idle_minutes: 45, summaries: [
    { date: "2026-12-08", first_line: "Kitt will use the Piper voice for Dutch.", vault: "processed" },
    { date: "2026-12-09", first_line: "Summary pending", vault: "pending" }] },
  switches: { discord: true, discord_approvals: false, discord_on: true, kitt: true, kitt_voice: true, kitt_voice_approve: false, kitt_speaks: true, kitt_run_work: true, kitt_acts: false, kitt_may: ["chat", "agents"] },
  usage: {
    days: ["2026-11-21", "2026-11-22", "2026-11-23", "2026-11-24", "2026-11-25", "2026-11-26", "2026-11-27"],
    llm: [4, 9, 2, 14, 7, 3, 6], claude_jobs: [1, 0, 2, 3, 1, 4, 2], inbox: [2, 5, 1, 6, 3, 8, 4], cap: 5,
    saved_minutes: { nieuws: 95, repo: 30 },
  },
  health: {
    last: at(-0.1),
    checks: { disk: { status: "OK", text: "40% used" }, gpu: { status: "WARN", text: "memory 1900 MiB", since: at(-3) }, backup: { status: "OK", text: "fresh" } },
    deploys: [{ name: "kitt", ok: true, at: at(-20), sha: "5815170abcdef", sync_error: null }],
    backup: { ok: true, at: at(-9), free_bytes: 80 * 2 ** 30, free_pct: 62 },
  },
};

const memEntry = (kind: string, about: string, name: string, body: string): object => ({
  id: `${kind}/${about}/${name}`, kind, about, name, body, added: at(-100), changed: at(-50), source: "inbox 266", link: "", status: "",
  pr: "", title: name, summary: body, kind_label: kind === "voorkeuren" ? "voorkeur" : "feit",
  added_local: "23-11 10:00", changed_local: "25-11 08:00",
});

const memory = {
  q: "", abouts: ["algemeen", "box", "homelab"],
  sections: [
    { kind: "voorkeuren", count: 2, truncated: false, entries: [memEntry("voorkeuren", "algemeen", "kleine-prs", "Keep PRs small, one subject per PR."), memEntry("voorkeuren", "homelab", "engels", "Write new text in English.")] },
    { kind: "feiten", count: 1, truncated: false, entries: [memEntry("feiten", "box", "gpu", "The laptop has a GTX 1050 with 2048 MiB.")] },
    { kind: "geschiedenis", count: 1, truncated: false, entries: [{ ...memEntry("geschiedenis", "2026-11", "taak-269", "Task 269 removed the old Python inbox."), kind_label: "geschiedenis" }] },
  ],
};

export const HOME_STATE = homeState;

export const API: Record<string, unknown> = {
  "/api/session": { csrf_token: "test-token" },
  "/api/overview": overview,
  "/api/live": { ...overview.live, activity: overview.status.activity },
  "/api/forge": { running: false },
  "/api/voice": { enabled: true, approve: false, reachable: true, voice: "en_US-lessac-medium",
    chosen: { en: "en_US-lessac-medium", nl: "nl_NL-pim-medium" }, voices: [
    { id: "en_US-lessac-medium", name: "Lessac", language: "en_US", description: "American English, female", sample_url: "/api/voice/en_US-lessac-medium/sample" },
    { id: "en_US-ryan-medium", name: "Ryan", language: "en_US", description: "American English, male", sample_url: "/api/voice/en_US-ryan-medium/sample" },
    { id: "en_GB-alan-medium", name: "Alan", language: "en_GB", description: "British English, male", sample_url: "/api/voice/en_GB-alan-medium/sample" },
    { id: "nl_NL-pim-medium", name: "Pim", language: "nl_NL", description: "Dutch, male", sample_url: "/api/voice/nl_NL-pim-medium/sample" }] },
  "/api/home/state": homeState,
  "/api/home/items": {
    reachable: true, home_control: true, missing: [],
    areas: [{ area: "Office", items: [{ id: "light.desk", name: "Desk", kind: "light", shown: true, card: true }] }],
    clients: { kitt: { switch: true, home_control: true }, homelab: { switch: true, home_control: true },
      discord: { switch: false, home_control: false } },
  },
  "/api/own": {
    switch: false, enabled: false, presence_entities: ["person.chris"], setup_done: true, dark: { mode: "sunset", time: "20:00" },
    usage_limit: { state: "not_reached", reached: false, resets_at: null, since: null, known: true, source: "inbox task" }, may_start_tasks: true,
  },
  "/api/own/candidates": {
    reachable: true,
    entities: [{ id: "person.chris", name: "Chris", kind: "person", state: "home" }],
  },
  "/api/jobs-page": {
    claude_runs_today: 2, claude_cap: 5, timezone: "Europe/Amsterdam", refresh: false,
    drafts: [{ id: 7, status: "ready", request: "Every Monday, summarise the week" }],
    catalogue: [{ name: "inbox-digest", error: null, on: false, what: "Daily digest of the inbox", when: "every day 18:00", model: "local", deliver: "ntfy", fill: null },
      { name: "repo-watch", error: null, on: true, what: "Watches the repos", when: "elk uur", model: "Claude", deliver: "page", fill: "repo" }],
    jobs: [{ name: "morning-news", error: null, kind: "schema", model: "local", when: "every day 07:00", next: "tomorrow 07:00", paused: false, last: "today 07:00" },
      { name: "broken", error: "bad frontmatter" }],
    runs: [{ id: 1, job: "morning-news", job_url: "/job/morning-news", due: "today 07:00", status: "ok", status_label: "ok", url: "/run/1", model: "local", manual: false, pr: null, summary: "Three items." },
      { id: 2, job: "repo-watch", job_url: "/job/repo-watch", due: "yesterday 22:00", status: "failed", status_label: "failed", url: "/run/2", model: "Claude", manual: true, pr: "https://github.com/example/homelab/pull/9", summary: "Timed out." }],
  },
  "/api/tasks": tasks,
  "/api/tasks/270": taskDetail,
  "/api/briefs": {
    error: null, timezone: "Europe/Amsterdam", without_me: "on", refresh: false,
    drafts: [brief("H-030", "A draft brief", "draft", ["build", "build-without-me", "park"])],
    approved: [brief("H-029", "The styles as SCSS", "approved", [], { id: 270, url: "/task/270" }), brief("H-031", "Another approved brief", "approved", ["build", "park"])],
    needs_design: [brief("H-032", "Needs design", "needs-design", [])],
    builds: [{ id: 270, label: "inbox #270", url: "/task/270", status: "running", status_label: "running", what: "Build H-029", repo: "homelab", source: "inbox", created: at(-40), ended: null, pr_number: null, pr_url: null }],
    counts: [{ status: "approved", count: 2 }, { status: "draft", count: 1 }],
  },
  "/api/memory": memory,
  "/api/skills": {
    intro: "The merged skills, with the jobs that use them.", empty: "No skills.", proposals_empty: "No proposals.",
    skills: [{ name: "build-endpoint", description: "Implement a server-side endpoint", jobs: ["morning-news", "repo-watch"] }, { name: "write-docs", description: "Write a document from the code", jobs: [] }],
    proposals: [{ name: "fix-flaky-tests", pr_url: "https://github.com/example/homelab/pull/12", task_id: 260, created: "26-11 09:30" }],
  },
  "/api/search/filters": { projects: ["homelab", "kitt"], types: ["brief", "doc"], chunks: 1200 },
  "/api/ssh": {
    user: "claude", confirm_minutes: 10,
    history: [{ status: "ok", summary: "windows-pc ssh-ed25519 SHA256:abc", result: "Added to authorized_keys", at: at(-72), by: "phone" },
      { status: "waiting", summary: "laptop ssh-ed25519 SHA256:def", result: "Waiting for confirmation", at: at(-1), by: "phone" }],
  },
};

/**
 * A log that is already finished: the log stream sends these lines and `done` and closes, so the page has nothing left to
 * wait for and does not reconnect. (Live behaviour is tested against the stream-holding mock server in mock-server.ts.)
 */
export const LOG = { lines: [{ at: at(-0.3), kind: "info", text: "started" }, { at: at(-0.2), kind: "info", text: "running tests" }], next: 2, done: true };
