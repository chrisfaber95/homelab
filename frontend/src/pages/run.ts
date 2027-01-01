// The page of one job run ("/run/<id>"). Data from GET /api/run/<id>, then pushed on GET /api/stream/run/<id>. While the
// log is open its stream is the tab's one stream (src/stream.ts); it ends with the final state of the run.
import { getJson } from "../api/client";
import type { components } from "../api/schema";
import { el, partsOf } from "../dom";
import { LogView } from "../log";
import { subscribe } from "../stream";
import { form, gone, heading } from "./job-parts";
import { link } from "./jobs";

type RunDetail = components["schemas"]["RunDetail"];

export async function renderRun(main: HTMLElement, id: string): Promise<void> {
  const error = el("p", { class: "st failed" });
  const log = el("div", { class: "log", role: "log" });
  let logView: LogView | undefined;
  const show = partsOf(main);

  const state = (d: RunDetail): void => {
    show([
      { key: "title", build: () => el("h1", {}, "Job ", link(d.job_url, d.job)) },
      { key: "status", data: [d.due, d.status, d.status_label, d.model], build: () => el("div", { class: "row-title" },
        el("span", { text: d.due }), el("span", { class: `st run-${d.status}`, text: d.status_label }),
        el("span", { text: d.model === "local" ? "local model" : d.model })) },
      { key: "text", data: d.text, build: () => el("pre", { text: d.text }) },
      d.note ? { key: "note", data: d.note, build: () => el("p", { class: "muted", text: d.note ?? "" }) } : null,
      { key: "error", build: () => error },
      d.cancellable ? { key: "cancel", build: () => form(`/run/${id}/cancel`, error, "Cancel", "ghost", [], `/run/${id}`) } : null,
      ...(d.log_key ? [heading("Log"), { key: "log", build: () => log }] : [])]);
    // A queued run has no lines yet, and its start is news on the run's own stream: the log opens once it runs.
    if (!d.log_key || d.status === "queued" || logView) return;
    logView = new LogView(d.log_key, log, (end) => { if (end) state(end as RunDetail); });
    logView.start();
  };
  const first = await getJson<RunDetail>(`/api/run/${id}`);
  subscribe({ url: `/api/stream/run/${id}`, end: ["gone"], on: {
    state: (d) => state(d as RunDetail),
    gone: () => show(gone(`Run #${id}`, "This run was deleted.")),
  } });
  state(first);
}
