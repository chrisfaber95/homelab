// The job pages: one job ("/job/<name>"), a draft ("/draft/<id>"), a run ("/run/<id>") and Research ("/research").
// Data from GET /api/job/<name>, /api/draft/<id>, /api/run/<id> and /api/research. The forms post to the same URLs as
// before; an error comes back as `{error}` and is shown on the page, a redirect is followed.
import { getJson } from "../api/client";
import type { components } from "../api/schema";
import { el, type Child } from "../dom";
import { submitForm } from "../form";
import { LogView } from "../log";
import { empty, link, runRow } from "./jobs";

/**
 * Still a timer, for the job, draft and run pages: push is impossible for now because the backend has
 * no stream for those pages (only log, overview, tasks, jobs and briefs; docs/dashboard.md, "Push streams").
 */
export function reloadWhile(refresh: boolean): void {
  if (refresh) setTimeout(() => location.reload(), 20_000);
}

type JobFacts = components["schemas"]["JobFacts"];
type JobDetail = components["schemas"]["JobDetail"];
type DraftDetail = components["schemas"]["DraftDetail"];
type RunDetail = components["schemas"]["RunDetail"];
type ResearchPage = components["schemas"]["ResearchPage"];

const MODES: Record<string, string> = {
  quick: "quick: a few minutes, a handful of sources",
  deep: "deep: up to the limit of an inbox task",
};
const DELIVER: Record<string, string> = { page: "the page only", ntfy: "ntfy (push)", conversation: "the conversation (Discord)" };

const failed = (text: string): HTMLElement => el("p", { class: "st failed", text });

/** A form that posts in the background to `action` (the CSRF token is added); `next` is where a 303 leads, else the redirect is followed. */
function form(action: string, error: HTMLElement, button: string, cls: string | undefined, inner: Child[] = [], next?: string): HTMLElement {
  const f = el("form", { method: "post", action }, ...inner, el("button", cls ? { class: cls, text: button } : { text: button }));
  f.addEventListener("submit", (ev) => {
    ev.preventDefault();
    const fields = Object.fromEntries([...new FormData(f as HTMLFormElement)].map(([k, v]) => [k, String(v)]));
    void submitForm(action, fields, error, next);
  });
  return f;
}

const textarea = (name: string, label: string, value: string, attrs: Record<string, string> = {}): HTMLElement =>
  el("textarea", { name, required: "", "aria-label": label, ...attrs, text: value });

/** The facts of a job, as the job page and the draft page show them, with the instruction. */
export function factsView(f: JobFacts): Child[] {
  const rows: [string, Child | Child[]][] = [
    ["When", [f.when || "-", " ", el("span", { class: "muted", text: `(${f.schedule}, ${f.timezone})` })]],
    ["Next times", f.paused ? "paused" : f.next_times.join(", ")],
    ["Kind", f.kind],
    ["Model", f.model === "local" ? "local (free)" : "Claude (counts towards the daily limit)"],
  ];
  if (f.mode) rows.push(["Mode", MODES[f.mode] ?? f.mode]);
  if (f.repo) rows.push(["Repo", f.repo]);
  if (f.script) rows.push(["Script", el("code", { text: f.script })]);
  if (f.sources.length) rows.push(["Sources", f.sources.flatMap((s, i) => (i ? [el("br"), s] : [s]))]);
  rows.push(["Result to", DELIVER[f.deliver] ?? f.deliver]);
  if (f.nothing !== null) rows.push(["Nothing to report", el("pre", { text: f.nothing })]);
  rows.push(["Skills", f.skills.length ? f.skills.flatMap((s, i) => (i ? [", ", link("/skills", s)] : [link("/skills", s)])) : "-"]);
  if (f.minutes !== null) rows.push(["Saves", `${f.minutes} min per run`]);
  return [el("dl", {}, ...rows.flatMap(([k, v]) => [el("dt", { text: k }), el("dd", {}, ...(Array.isArray(v) ? v : [v]))])),
    el("h2", { text: "Instruction" }), el("pre", { text: f.instruction })];
}

const runs = (list: JobDetail["runs"]): HTMLElement[] => (list.length ? list.map(runRow) : [empty("No runs yet.")]);

export async function renderJob(main: HTMLElement, name: string): Promise<void> {
  let d: JobDetail;
  try {
    d = await getJson<JobDetail>(`/api/job/${name}`);
  } catch (ex) {
    if (name === "research") return renderResearch(main); // the page of research questions, unless a job has that name
    throw ex;
  }
  const error = el("p", { class: "st failed" });
  const url = `/job/${name}`;
  const parts: Child[] = [el("h1", { text: `Job ${name}` }), error];
  if (d.error || !d.facts) {
    parts.push(failed(`Error in the file: ${d.error ?? ""}`));
  } else {
    parts.push(...factsView(d.facts),
      form(`${url}/run`, error, "Run now", undefined),
      form(`${url}/${d.paused ? "resume" : "pause"}`, error, d.paused ? "Resume" : "Pause", d.paused ? undefined : "ghost"),
      el("h2", { text: "Change" }),
      form(`${url}/change`, error, "Draft a change", undefined,
        [textarea("text", "What to change", "", { placeholder: "For example: at 8:00 instead of 7:00" })]));
  }
  parts.push(el("h2", { text: "History" }), ...runs(d.runs),
    el("h2", { text: "File" }), form(`${url}/save`, error, "Save", undefined, [textarea("text", "Job file", d.text, { rows: "14" })]),
    form(`${url}/delete`, error, "Delete job", "ghost"));
  main.replaceChildren(...parts.filter((p): p is Node | string => Boolean(p)));
  reloadWhile(d.refresh);
}

export async function renderDraft(main: HTMLElement, id: string): Promise<void> {
  const d = await getJson<DraftDetail>(`/api/draft/${id}`);
  const error = el("p", { class: "st failed" });
  const parts: Child[] = [el("h1", { text: `Draft #${d.id}${d.base ? ` for ${d.base}` : ""}` }), el("pre", { text: d.request })];
  if (d.status === "drafting") {
    parts.push(el("p", { class: "muted", text: "Claude is drafting the job…" }));
  } else if (d.status === "failed") {
    parts.push(failed(`Failed: ${d.error ?? ""}`));
  } else if (d.status === "confirmed" || d.status === "cancelled") {
    parts.push(el("p", { class: "muted", text: d.status === "confirmed" ? "Confirmed." : "Cancelled." }));
  } else {
    if (d.facts) parts.push(...factsView(d.facts));
    if (d.text_error) error.textContent = d.text_error;
    parts.push(error,
      form(`/draft/${d.id}/confirm`, error, "Confirm", undefined, [el("h2", { text: "File" }), textarea("text", "Job file", d.text, { rows: "14" })]),
      form(`/draft/${d.id}/cancel`, error, "Cancel", "ghost", [], "/jobs"));
  }
  main.replaceChildren(...parts.filter((p): p is Node | string => Boolean(p)));
  reloadWhile(d.refresh);
}

export async function renderRun(main: HTMLElement, id: string): Promise<void> {
  const d = await getJson<RunDetail>(`/api/run/${id}`);
  const error = el("p", { class: "st failed" });
  const log = d.log_key ? el("div", { class: "log", role: "log", "data-key": d.log_key }) : null;
  const parts: Child[] = [
    el("h1", {}, "Job ", link(d.job_url, d.job)),
    el("div", { class: "row-title" }, el("span", { text: d.due }), el("span", { class: `st run-${d.status}`, text: d.status_label }),
      el("span", { text: d.model === "local" ? "local model" : d.model })),
    el("pre", { text: d.text }),
    d.note ? el("p", { class: "muted", text: d.note }) : null,
    error,
    d.cancellable ? form(`/run/${d.id}/cancel`, error, "Cancel", "ghost", [], `/run/${d.id}`) : null,
    log ? el("h2", { text: "Log" }) : null, log];
  main.replaceChildren(...parts.filter((p): p is Node | string => Boolean(p)));
  if (log && d.log_key) new LogView(d.log_key, log).start();
  reloadWhile(d.refresh);
}

export async function renderResearch(main: HTMLElement): Promise<void> {
  const d = await getJson<ResearchPage>("/api/research");
  const error = el("p", { class: "st failed" });
  main.replaceChildren(
    el("h1", { text: "Research" }),
    el("p", { class: "muted" }, "One question, one report with sources. The private search index first, then the web. ",
      el("b", { text: "quick" }), ": a few minutes, a handful of sources. ", el("b", { text: "deep" }),
      ": up to the limit of an inbox task. "
      + `Every question counts as a Claude run for the daily limit (${d.claude_runs_today} of ${d.claude_cap} today). `
      + "Read only: there is never a commit or PR."),
    error,
    form("/research/ask", error, "Start research", undefined, [
      el("label", { for: "rq", text: "Question" }), textarea("question", "Question", "", { id: "rq" }),
      el("label", { for: "rm", text: "Mode" }),
      el("select", { name: "mode", id: "rm" }, ...d.modes.map((m) => el("option", { value: m, text: m })))], "/research"),
    el("h2", { text: "Reports" }),
    ...(d.runs.length ? d.runs.map(runRow) : [empty("No questions yet.")]),
    el("p", { class: "muted" }, "Scheduled research is listed as a job (", el("code", { text: "kind: research" }), ") on the Jobs tab."));
  reloadWhile(d.refresh);
}
