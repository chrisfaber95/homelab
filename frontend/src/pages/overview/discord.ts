// The Discord card.
import type { components } from "../../api/schema";
import { el } from "../../dom";
import { note } from "./parts";
import { switchForm } from "./switches";

type Overview = components["schemas"]["Overview"];

export function discord(s: Overview["switches"], csrf: string): HTMLElement {
  const row = (name: "discord" | "discord_approvals", title: string, what: string): HTMLElement =>
    el("div", { class: "switch-row" },
      el("div", {}, el("strong", { text: title }), " ", el("span", { class: "note", text: what }), el("br"),
        el("span", { id: `switch-${name}`, role: "status", text: s[name] ? "On" : "Off" })),
      switchForm(name, s[name], csrf));
  return el("section", { id: "discord", class: "sec-discord" },
    el("div", { class: "section-head" }, el("h2", { text: "Discord" }), note("chat with the box")),
    row("discord", "Discord", "the bot and its messages"),
    s.discord_on ? null : note("Discord is off: nothing is sent or read; what is written meanwhile arrives when it is switched on."),
    row("discord_approvals", "Approvals from Discord", "build buttons and their confirm"));
}
