// The Jobs card: seven days of runs and the next 24 hours.
import type { components } from "../../api/schema";
import { el } from "../../dom";
import { link } from "./parts";

type Overview = components["schemas"]["Overview"];

export function timeline(t: Overview["timeline"]): HTMLElement {
  if (!t.lanes.length) {
    return el("p", { class: "empty" }, "No jobs yet. ", link("/jobs", "Make a job"),
      " and it shows up here with its runs and its next times.");
  }
  const left = (x: number): string => `left:${x.toFixed(2)}%`;
  const days = t.ticks.filter((k) => k.day).map((k) => el("i", { class: "tl-day", style: left(k.x) }));
  const rows = t.lanes.map((lane) => {
    const sub = lane.state === "deleted" ? "deleted" : lane.state === "error" ? "error in the file"
      : lane.state === "paused" ? "paused" : `${lane.model === "local" ? "local" : "Claude"}, ${lane.when ?? ""}`;
    const marks = lane.marks.map((m) => el("a", {
      class: `mk ${m.status}`, style: left(m.x), href: m.link, title: m.label, "aria-label": m.label }));
    return el("div", { class: "tl-row" },
      el("div", { class: "tl-name" }, link(`/job/${lane.name}`, lane.name), el("small", { text: sub })),
      el("div", { class: "tl-lane" }, ...days.map((n) => n.cloneNode() as HTMLElement), el("i", { class: "tl-now" }), ...marks));
  });
  const legend = [["ok", "succeeded"], ["pr", "PR"], ["failed", "failed"], ["held", "waiting or question"],
    ["running", "running"], ["plan", "planned"]] as const;
  return el("div", {},
    el("div", { class: "tl" },
      el("div", { class: "tl-scale", "aria-hidden": "true" },
        ...t.ticks.map((k) => el("span", { style: left(k.x), text: k.label })),
        el("span", { class: "now", style: `left:${t.now_x}%`, text: "now" })), ...rows),
    el("div", { class: "legend" }, ...legend.map(([k, v]) => el("span", {}, el("i", { class: `mk ${k}` }), v))));
}
