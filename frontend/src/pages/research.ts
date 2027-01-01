// The Research page ("/research"). Data from GET /api/research, then pushed on GET /api/stream/research.
import { getJson } from "../api/client";
import type { components } from "../api/schema";
import { el, partsOf } from "../dom";
import { subscribe } from "../stream";
import { form, heading, runParts, textarea } from "./job-parts";

type ResearchPage = components["schemas"]["ResearchPage"];

const intro = (d: ResearchPage): HTMLElement => el("p", { class: "muted" },
  "One question, one report with sources. The private search index first, then the web. ",
  el("b", { text: "quick" }), ": a few minutes, a handful of sources. ", el("b", { text: "deep" }),
  ": up to the limit of an inbox task. "
  + `Every question counts as a Claude run for the daily limit (${d.claude_runs_today} of ${d.claude_cap} today). `
  + "Read only: there is never a commit or PR.");

export async function renderResearch(main: HTMLElement): Promise<void> {
  const error = el("p", { class: "st failed" });
  const show = partsOf(main);
  const ask = (modes: string[]): HTMLElement => form("/research/ask", error, "Start research", undefined, [
    el("label", { for: "rq", text: "Question" }), textarea("question", "Question", "", { id: "rq" }),
    el("label", { for: "rm", text: "Mode" }),
    el("select", { name: "mode", id: "rm" }, ...modes.map((m) => el("option", { value: m, text: m })))], "/research");

  const state = (d: ResearchPage): void => show([
    { key: "title", build: () => el("h1", { text: "Research" }) },
    { key: "intro", data: [d.claude_runs_today, d.claude_cap], build: () => intro(d) },
    { key: "error", build: () => error },
    { key: "ask", build: () => ask(d.modes) },
    heading("Reports"), ...runParts(d.runs, "No questions yet."),
    { key: "scheduled", build: () => el("p", { class: "muted" },
      "Scheduled research is listed as a job (", el("code", { text: "kind: research" }), ") on the Jobs tab.") }]);
  state(await getJson<ResearchPage>("/api/research"));
  subscribe({ url: "/api/stream/research", on: { state: (d) => state(d as ResearchPage) } });
}
