// The Jobs page ("/jobs") with the catalogue: the counter, the new-job form, open drafts, the catalogue of agents/,
// all jobs and the latest runs. Data from GET /api/jobs-page; the forms are plain HTML forms with the CSRF field.
import { csrfToken, getJson } from "../api/client";
import type { components } from "../api/schema";
import { el, listEnd, meta, reconcile, type Child } from "../dom";
import { subscribe } from "../stream";

type JobsPage = components["schemas"]["JobsPage"];
type Agent = components["schemas"]["CatalogueAgent"];
type Job = components["schemas"]["JobSummary"];
type Run = components["schemas"]["JobRunSummary"];

export const link = (href: string, text: string): HTMLElement => el("a", { href, text });
const failed = (text: string): HTMLElement => el("span", { class: "st failed", text });
export const empty = (text: string): HTMLElement => el("p", { class: "empty", text });

function form(csrf: string, action: string, button: string, cls?: string, ...inner: Child[]): HTMLElement {
  return el("form", { method: "post", action },
    el("input", { type: "hidden", name: "csrf", value: csrf }), ...inner,
    el("button", cls ? { class: cls, text: button } : { text: button }));
}

function agentRow(a: Agent, csrf: string): HTMLElement {
  if (a.error) return el("div", { class: "row" }, el("div", { class: "row-title" }, a.name, failed("error in the file")), meta(a.error));
  const action = a.on ? link(`/job/${a.name}`, "is on") : form(csrf, `/agents/${a.name}/on`, "Switch on", "small");
  return el("div", { class: "row" },
    el("div", { class: "row-title" }, a.name, el("span", {}, action)),
    el("p", { class: "muted", text: a.what ?? "" }),
    meta(a.when, `model: ${a.model}`, `delivers: ${a.deliver}`, a.fill ? `to fill in when switching on: ${a.fill}` : ""));
}

function jobRow(j: Job): HTMLElement {
  const head = link(`/job/${j.name}`, j.name);
  if (j.error) return el("div", { class: "row" }, el("div", { class: "row-title" }, head, failed("error in the file")), meta(j.error));
  return el("div", { class: "row" },
    el("div", { class: "row-title" }, head, el("span", { text: `${j.kind}, ${j.model}` })),
    meta(j.when, `next: ${j.next}`, j.last ? `last: ${j.last}` : ""));
}

export function runRow(r: Run): HTMLElement {
  return el("div", { class: "row" },
    el("div", { class: "row-title" }, link(r.job_url, r.job), link(r.url, r.due),
      el("span", { class: `st run-${r.status}`, text: r.status_label })),
    meta(r.model === "local" ? "local model" : r.model, r.manual ? "run now" : "", r.pr ? link(r.pr, "PR") : "", r.summary));
}

export async function renderJobs(main: HTMLElement): Promise<void> {
  const [d, csrf] = await Promise.all([getJson<JobsPage>("/api/jobs-page"), csrfToken()]);
  const counter = el("p", { class: "muted" });
  const draftsHead = el("h2", { text: "Drafts" });
  const draftsEnd = listEnd();
  const catalogueEnd = listEnd();
  const jobsEnd = listEnd();
  const runsEnd = listEnd();
  main.replaceChildren(
    el("h1", { text: "Jobs" }), counter,
    el("p", {}, link("/research", "Ask a research question")),
    form(csrf, "/jobs/draft", "Draft a job", undefined,
      el("label", { for: "jobtext", text: "What should the job do, and when?" }),
      el("textarea", { name: "text", id: "jobtext", required: "", placeholder: "For example: every weekday at 7:00, tell me what went wrong overnight" })),
    draftsHead, draftsEnd,
    el("h2", { text: "Catalogue" }),
    el("p", { class: "muted" }, "Ready-made agents from ", el("code", { text: "agents/" }),
      " in the repo. Switching one on first shows the job file; the job exists only after Confirm."),
    catalogueEnd,
    el("h2", { text: "All jobs" }), jobsEnd,
    el("h2", { text: "Latest runs" }), runsEnd);
  // Push (docs/dashboard.md, "Push streams"): the state at once, then one event per change. Only changed rows are
  // redrawn, so the draft form's typed text, the scroll position and anything open survive.
  const show = (j: JobsPage): void => {
    counter.textContent = `Claude runs by jobs today: ${j.claude_runs_today} of ${j.claude_cap}. Times in ${j.timezone}.`;
    draftsHead.hidden = !j.drafts.length;
    reconcile(draftsEnd, j.drafts, (x) => String(x.id), (x) =>
      el("div", { class: "row" }, el("div", { class: "row-title" }, link(`/draft/${x.id}`, `draft #${x.id}`), el("span", { text: x.request }))));
    reconcile(catalogueEnd, j.catalogue, (a) => a.name, (a) => agentRow(a, csrf), empty("No agents."));
    reconcile(jobsEnd, j.jobs, (x) => x.name, jobRow, empty("No jobs yet."));
    reconcile(runsEnd, j.runs, (r) => String(r.id), runRow, empty("No runs yet."));
  };
  show(d);
  subscribe({ url: "/api/stream/jobs", on: { state: (x) => show(x as JobsPage) } });
}
