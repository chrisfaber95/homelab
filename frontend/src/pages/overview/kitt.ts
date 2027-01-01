// The Kitt card: what kitt is allowed to do.
import type { components } from "../../api/schema";
import { el } from "../../dom";
import { note } from "./parts";
import { switchForm } from "./switches";

type Overview = components["schemas"]["Overview"];

export function kitt(s: Overview["switches"], csrf: string): HTMLElement {
  return el("section", { id: "kitt", class: "sec-discord" },
    el("div", { class: "section-head" }, el("h2", { text: "Kitt" }), note("the cockpit app")),
    el("div", { class: "switch-row" },
      el("div", {}, el("strong", { text: "Kitt" }), " ", el("span", { class: "note", text: "chat, agents, dashboard, logs and approvals in the app" }),
        el("br"), el("span", { id: "switch-kitt", role: "status", text: s.kitt ? "On" : "Off" }), " ",
        el("span", { class: "note", text: `may: ${s.kitt_may.join(", ") || "nothing"}` })),
      switchForm("kitt", s.kitt, csrf)),
    el("div", { class: "switch-row" },
      el("div", {}, el("strong", { text: "Kitt speaks up" }), " ", el("span", { class: "note", text: "greeting, announcements and the morning briefing; off sends none of them anywhere" }),
        el("br"), el("span", { id: "switch-kitt_speaks", role: "status", text: s.kitt_speaks ? "On" : "Off" })),
      switchForm("kitt_speaks", s.kitt_speaks, csrf)),
    el("div", { class: "switch-row" },
      el("div", {}, el("strong", { text: "Kitt uses Claude" }), " ", el("span", { class: "note", text: "on: Claude (Haiku) reads home commands and answers; off: the local model and the private search" }),
        el("br"), el("span", { id: "switch-kitt_claude", role: "status", text: s.kitt_claude ? "On" : "Off" })),
      switchForm("kitt_claude", s.kitt_claude, csrf)),
    el("div", { class: "switch-row" },
      el("div", {}, el("strong", { text: "Kitt's lookup may act" }), " ", el("span", { class: "note", text: "on: kitt's lookup run (Claude on the box) may run commands, change files, start tasks and jobs, restart services and merge PRs; off: it only looks things up" }),
        el("br"), el("span", { id: "switch-kitt_assist_acts", role: "status", text: s.kitt_assist_acts ? "On" : "Off" })),
      switchForm("kitt_assist_acts", s.kitt_assist_acts, csrf)),
    el("div", { class: "switch-row" },
      el("div", {}, el("strong", { text: "Kitt may run work" }), " ", el("span", { class: "note", text: "on: kitt's working session may start inbox tasks and subagents; off: a request for big work is refused and no task starts" }),
        el("br"), el("span", { id: "switch-kitt_run_work", role: "status", text: s.kitt_run_work ? "On" : "Off" })),
      switchForm("kitt_run_work", s.kitt_run_work, csrf)));
}
