// Kitt's voice (H-033): its own switches and the voice picker. Voice is off while the kitt switch is.
import type { components } from "../../api/schema";
import { el } from "../../dom";
import { voicePicker } from "../voice";
import { note } from "./parts";
import { switchForm } from "./switches";

type Overview = components["schemas"]["Overview"];

export function kittVoice(s: Overview["switches"], csrf: string): HTMLElement {
  const row = (name: "kitt_voice" | "kitt_voice_approve", title: string, what: string): HTMLElement =>
    el("div", { class: "switch-row" },
      el("div", {}, el("strong", { text: title }), " ", el("span", { class: "note", text: what }), el("br"),
        el("span", { id: `switch-${name}`, role: "status", text: s[name] ? "On" : "Off" })),
      switchForm(name, s[name], csrf));
  return el("section", { id: "kitt-voice", class: "sec-discord" },
    el("div", { class: "section-head" }, el("h2", { text: "Kitt voice" }), note("speak to kitt and hear it answer")),
    row("kitt_voice", "Voice", "the mic button in kitt; off hides it"),
    s.kitt ? null : note("Kitt is off, so voice is off too."),
    row("kitt_voice_approve", "Approve by voice", "approve a brief by saying yes; off by default"),
    voicePicker());
}
