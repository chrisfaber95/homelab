// The Services card, with how to start the designer.
import type { components } from "../../api/schema";
import { el } from "../../dom";
import { link, note } from "./parts";

type Overview = components["schemas"]["Overview"];

export function services(list: Overview["services"]): HTMLElement[] {
  const address = (a: string): HTMLElement =>
    /^https?:\/\//.test(a) ? link(a, a.split("://", 2)[1] ?? a) : el("code", { text: a });
  const facts = list.flatMap((s) => [el("dt", { text: s.name }),
    el("dd", {}, address(s.address), el("br"), el("span", { class: "muted", text: s.note }))]);
  const pre = el("pre", { text: "ssh homelab-claude\ntmux new -A -s designer\ncd ~/dev/product && claude" });
  return [facts.length ? el("dl", { class: "facts" }, ...facts) : el("p", { class: "empty", text: "No services in config/services.conf." }),
    el("h3", { text: "Run the designer" }),
    note("From your PC with Tailscale on, as ", el("code", { text: "claude" }), ". tmux keeps the session alive if SSH drops; to get back in, run the first two lines again."),
    pre,
    note("It interviews you and merges the brief as a draft; approve it on the ", link("/briefs", "Briefs"),
      " tab. More in docs/briefs.md.")];
}
