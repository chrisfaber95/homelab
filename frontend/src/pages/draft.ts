// The page of a job draft ("/draft/<id>"). Data from GET /api/draft/<id>, then pushed on GET /api/stream/draft/<id>.
import { getJson } from "../api/client";
import type { components } from "../api/schema";
import { el, partsOf, type Part } from "../dom";
import { subscribe } from "../stream";
import { factsParts, failed, FileField, form, gone } from "./job-parts";

type DraftDetail = components["schemas"]["DraftDetail"];

const SAYS: Record<string, string> = { drafting: "Claude is drafting the job…", confirmed: "Confirmed.", cancelled: "Cancelled." };

export async function renderDraft(main: HTMLElement, id: string): Promise<void> {
  const error = el("p", { class: "st failed" });
  const file = new FileField();
  const show = partsOf(main);

  const ready = (d: DraftDetail): (Part | null)[] => [
    ...(d.facts ? factsParts(d.facts) : []),
    d.text_error ? { key: "invalid", data: d.text_error, build: () => failed(d.text_error ?? "") } : null,
    { key: "error", build: () => error },
    { key: "file", build: () => form(`/draft/${id}/confirm`, error, "Confirm", undefined, [el("h2", { text: "File" }), ...file.nodes]) },
    { key: "cancel", build: () => form(`/draft/${id}/cancel`, error, "Cancel", "ghost", [], "/jobs") }];

  const state = (d: DraftDetail): void => {
    file.show(d.text);
    const says = d.status === "failed" ? failed(`Failed: ${d.error ?? ""}`) : el("p", { class: "muted", text: SAYS[d.status] ?? "" });
    show([
      { key: "title", build: () => el("h1", { text: `Draft #${d.id}${d.base ? ` for ${d.base}` : ""}` }) },
      { key: "request", build: () => el("pre", { text: d.request }) },
      ...(d.status === "failed" || d.status in SAYS
        ? [{ key: "status", data: [d.status, d.error], build: () => says }] : ready(d))]);
  };
  state(await getJson<DraftDetail>(`/api/draft/${id}`));
  subscribe({ url: `/api/stream/draft/${id}`, end: ["gone"], on: {
    state: (d) => state(d as DraftDetail),
    gone: () => show(gone(`Draft #${id}`, "This draft was deleted.")),
  } });
}
