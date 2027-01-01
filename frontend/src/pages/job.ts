// The page of one job ("/job/<name>"). Data from GET /api/job/<name>, then pushed on GET /api/stream/job/<name>.
import { getJson } from "../api/client";
import type { components } from "../api/schema";
import { el, partsOf, type Part } from "../dom";
import { subscribe } from "../stream";
import { factsParts, failed, FileField, form, gone, heading, runParts, textarea } from "./job-parts";
import { renderResearch } from "./research";

type JobDetail = components["schemas"]["JobDetail"];

export async function renderJob(main: HTMLElement, name: string): Promise<void> {
  let first: JobDetail;
  try {
    first = await getJson<JobDetail>(`/api/job/${name}`);
  } catch (ex) {
    if (name === "research") return renderResearch(main); // the page of research questions, unless a job has that name
    throw ex;
  }
  const url = `/job/${name}`;
  const error = el("p", { class: "st failed" });
  const file = new FileField();
  const show = partsOf(main);
  const title: Part = { key: "title", build: () => el("h1", { text: `Job ${name}` }) };

  const actions = (paused: boolean): Part[] => [
    { key: "run", build: () => form(`${url}/run`, error, "Run now", undefined) },
    { key: "pause", data: paused, build: () => form(`${url}/${paused ? "resume" : "pause"}`, error, paused ? "Resume" : "Pause", paused ? undefined : "ghost") },
    heading("Change"),
    { key: "change", build: () => form(`${url}/change`, error, "Draft a change", undefined,
      [textarea("text", "What to change", "", { placeholder: "For example: at 8:00 instead of 7:00" })]) }];

  const state = (d: JobDetail): void => {
    file.show(d.text);
    show([title, { key: "error", build: () => error },
      ...(d.error || !d.facts
        ? [{ key: "broken", data: d.error, build: () => failed(`Error in the file: ${d.error ?? ""}`) }]
        : [...factsParts(d.facts), ...actions(d.paused)]),
      heading("History"), ...runParts(d.runs, "No runs yet."),
      heading("File"), { key: "file", build: () => form(`${url}/save`, error, "Save", undefined, file.nodes) },
      { key: "delete", build: () => form(`${url}/delete`, error, "Delete job", "ghost") }]);
  };
  state(first);
  subscribe({ url: `/api/stream/job/${name}`, end: ["gone"], on: {
    state: (d) => state(d as JobDetail),
    gone: () => show(gone(`Job ${name}`, "This job was deleted.")),
  } });
}
