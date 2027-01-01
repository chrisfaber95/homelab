// The "Changes on the box" card.
import type { components } from "../../api/schema";
import { el, meta } from "../../dom";
import { when } from "./parts";

type Overview = components["schemas"]["Overview"];

export function changes(list: Overview["changes"], tz: string): HTMLElement[] {
  if (!list.length) return [el("p", { class: "empty", text: "No changes yet." })];
  return list.map((c) => el("div", { class: "row" },
    el("div", { class: "row-title" }, el("span", { class: `st ${c.ok ? "ok" : "fail"}`, text: c.ok ? "ok" : "error" }),
      el("span", { text: c.text })),
    meta(when(c.at, tz), c.user, c.reason)));
}
