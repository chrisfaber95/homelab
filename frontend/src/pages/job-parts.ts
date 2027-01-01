// What the job, draft, run and research pages share: the forms, the facts of a job, and the field with a job file.
import type { components } from "../api/schema";
import { el, type Child, type Part } from "../dom";
import { submitForm } from "../form";
import { empty, link, runRow } from "./jobs";

type JobFacts = components["schemas"]["JobFacts"];
type JobDetail = components["schemas"]["JobDetail"];

const MODES: Record<string, string> = {
  quick: "quick: a few minutes, a handful of sources",
  deep: "deep: up to the limit of an inbox task",
};
const DELIVER: Record<string, string> = { page: "the page only", ntfy: "ntfy (push)", conversation: "the conversation (Discord)" };

export const failed = (text: string): HTMLElement => el("p", { class: "st failed", text });
/** What is left of a page when its item was deleted: the stream's `gone` event. */
export const gone = (title: string, text: string): Part[] => [
  { key: "title", build: () => el("h1", { text: title }) }, { key: "gone", build: () => failed(text) }];
export const heading = (text: string): Part => ({ key: `h2 ${text}`, build: () => el("h2", { text }) });

/** A form that posts in the background to `action` (the CSRF token is added); `next` is where a 303 leads, else the redirect is followed. */
export function form(action: string, error: HTMLElement, button: string, cls: string | undefined, inner: Child[] = [], next?: string): HTMLElement {
  const f = el("form", { method: "post", action }, ...inner, el("button", cls ? { class: cls, text: button } : { text: button }));
  f.addEventListener("submit", (ev) => {
    ev.preventDefault();
    const fields = Object.fromEntries([...new FormData(f as HTMLFormElement)].map(([k, v]) => [k, String(v)]));
    void submitForm(action, fields, error, next);
  });
  return f;
}

export const textarea = (name: string, label: string, value: string, attrs: Record<string, string> = {}): HTMLElement =>
  el("textarea", { name, required: "", "aria-label": label, ...attrs, text: value });

/** The field with a job's file. A new version of the file shows unless Chris has typed in it: then his text stays. */
export class FileField {
  private readonly area = textarea("text", "Job file", "", { rows: "14" }) as HTMLTextAreaElement;
  private readonly hint = el("p", { class: "muted", role: "status" });
  readonly nodes = [this.area, this.hint];
  private file = "";
  private untouched = "";

  show(text: string): void {
    if (text === this.file) return;
    this.file = text;
    if (this.area.value === this.untouched) {
      this.area.value = text;
      this.untouched = this.area.value; // not `text`: the browser rewrites its line ends
    } else {
      this.hint.textContent = "This file was changed while you were typing. Saving replaces that change.";
    }
  }
}

/** The facts of a job, as the job page and the draft page show them, with the instruction. */
export function factsParts(f: JobFacts): Part[] {
  return [{ key: "facts", data: f, build: () => factsList(f) }, heading("Instruction"),
    { key: "instruction", data: f.instruction, build: () => el("pre", { text: f.instruction }) }];
}

function factsList(f: JobFacts): HTMLElement {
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
  return el("dl", {}, ...rows.flatMap(([k, v]) => [el("dt", { text: k }), el("dd", {}, ...(Array.isArray(v) ? v : [v]))]));
}

/** The runs of a job, newest first, or the text that there are none. */
export const runParts = (runs: JobDetail["runs"], none: string): Part[] => (runs.length
  ? runs.map((r) => ({ key: `run ${r.id}`, data: r, build: () => runRow(r) }))
  : [{ key: "no runs", build: () => empty(none) }]);
