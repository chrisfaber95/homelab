// Kitt's conversation (H-037): the idle period and the summaries of ended conversations kitt saved.
import type { components } from "../../api/schema";
import { el } from "../../dom";
import { note } from "./parts";

type Overview = components["schemas"]["Overview"];

export function kittMemory(m: Overview["kitt_memory"], csrf: string): HTMLElement {
  const vault: Record<string, string> = {
    pending: "summary pending", waiting: "in the vault's inbox, not processed yet", processed: "processed by the vault",
    kept: "kept on the box only (the vault's inbox could not be written)",
  };
  return el("section", { id: "kitt-conversations", class: "sec-discord" },
    el("div", { class: "section-head" }, el("h2", { text: "Kitt conversations" }), note("what kitt remembers")),
    el("form", { class: "switch-row", method: "post", action: "/kitt/idle" },
      el("div", {}, el("strong", { text: "Idle period" }), " ",
        el("span", { class: "note", text: "after this many minutes without a message, the next one starts a fresh conversation; the old one is summarised" })),
      el("input", { type: "hidden", name: "csrf", value: csrf }),
      el("input", { id: "idle-minutes", type: "number", name: "minutes", min: "1", step: "1", value: String(m.idle_minutes), "aria-label": "Idle period in minutes" }),
      el("button", { text: "Save" })),
    el("h3", { text: "Saved summaries" }),
    m.summaries.length === 0
      ? note("No conversation has ended yet.")
      : el("ul", { id: "kitt-summaries", class: "saved" }, ...m.summaries.map((x) =>
          el("li", {}, el("span", { text: `${x.date}: ${x.first_line}` }), " ", el("span", { class: "note", text: vault[x.vault] ?? x.vault })))));
}
