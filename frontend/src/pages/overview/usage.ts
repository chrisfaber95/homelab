// The "This week" card.
import type { components } from "../../api/schema";
import { el, type Child } from "../../dom";
import { dayLabel, minutesText } from "../../format";

type Overview = components["schemas"]["Overview"];

function bars(values: number[], days: string[], cap?: number): HTMLElement {
  const top = Math.max(...values, cap ?? 0, 1);
  const cols = values.map((v, i) => el("i", {
    ...(i === values.length - 1 ? { class: "today" } : {}), style: `height:${(v / top * 100).toFixed(0)}%`,
    title: `${dayLabel(days[i] ?? "").short}: ${v}` }));
  const capLine = cap ? [el("span", { class: "cap", style: `bottom:${(cap / top * 100).toFixed(0)}%`, title: `daily limit ${cap}` })] : [];
  return el("div", {},
    el("div", { class: "bars", "aria-hidden": "true" }, ...cols, ...capLine),
    el("div", { class: "days", "aria-hidden": "true" }, ...days.map((d) => el("span", { text: dayLabel(d).weekday }))));
}

export function usage(u: Overview["usage"]): HTMLElement[] {
  const sum = (v: number[]): number => v.reduce((a, b) => a + b, 0);
  const last = (v: number[]): number => v[v.length - 1] ?? 0;
  const use = (label: string, value: Child[], ...rest: Child[]): HTMLElement =>
    el("div", { class: "use" }, el("div", {}, el("div", { class: "use-label", text: label }), el("div", { class: "use-value" }, ...value)), ...rest);
  const small = (text: string): HTMLElement => el("small", { text });
  const rows = [
    u.llm === null
      ? use("Local model", [small("the helper is not reachable")])
      : use("Local model", [String(sum(u.llm)), small(`calls, today ${last(u.llm)}`)], bars(u.llm, u.days)),
    use("Claude for jobs", [String(sum(u.claude_jobs)), small(`runs, today ${last(u.claude_jobs)} of ${u.cap}`)],
      bars(u.claude_jobs, u.days, u.cap)),
    use("Claude for your tasks", [String(sum(u.inbox)), small(`tasks, today ${last(u.inbox)}`)], bars(u.inbox, u.days)),
  ];
  const kinds = Object.entries(u.saved_minutes).sort((a, b) => b[1] - a[1]);
  rows.push(use("Time saved by jobs", [minutesText(kinds.reduce((a, [, v]) => a + v, 0))],
    kinds.length
      ? el("ul", { class: "saved" }, ...kinds.map(([k, v]) => el("li", {}, el("span", { text: k }), el("b", { text: minutesText(v) }))))
      : el("p", { class: "saved" }, "Counts successful runs of jobs with ", el("code", { text: "minutes" }), " in their file.")));
  return rows;
}
