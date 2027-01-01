// Forge (H-015): state, Start and Stop. Talks to the inbox only (/api/forge*), which calls forge.
import { postForm } from "../../api/client";
import type { components } from "../../api/schema";
import { el } from "../../dom";
import { link, note } from "./parts";

type ForgeState = components["schemas"]["ForgeState"];

const UNREACHABLE = "Forge is not reachable.";

export function forge(address: string): HTMLElement {
  const page = /^https?:\/\//.test(address) ? [" ", link(address, "Forge page")] : [];
  return el("section", { id: "forge", class: "sec-forge" },
    el("div", { class: "section-head" }, el("h2", { text: "Forge" }), note("autopilot", ...page)),
    el("p", { id: "forge-status", class: "note", role: "status", text: "Checking forge..." }),
    el("div", { class: "forge-actions" },
      el("button", { type: "button", "data-forge": "start", text: "Start" }), " ",
      el("button", { type: "button", class: "ghost", "data-forge": "stop", text: "Stop" })));
}

function say(text: string, error = false): void {
  const status = document.getElementById("forge-status");
  if (!status || (status.textContent === text && status.classList.contains("error") === error)) return;
  status.classList.toggle("error", error);
  status.textContent = text;
}

function show(d: ForgeState): void {
  if (d.running && d.fault) say(`Needs you: ${d.fault}`, true);
  else say(d.running ? `Running${d.step ? `: ${String(d.step)}` : ""}${d.project ? ` (${d.project})` : ""}` : "Stopped");
}

/** Shows forge's state in the card: the overview's stream carries it as `forge` in every state, null when it is away. */
export function showForge(live: unknown): void {
  const { forge: state } = live as { forge?: ForgeState | null };
  if (state) show(state);
  else if (state === null) say(UNREACHABLE, true);
}

export function forgeControls(): void {
  const buttons = document.querySelectorAll<HTMLButtonElement>("#forge button[data-forge]");
  for (const b of buttons) {
    b.addEventListener("click", async () => {
      buttons.forEach((x) => { x.disabled = true; });
      try {
        const r = await postForm(`/api/forge/${b.dataset.forge}`);
        const d = await r.json() as ForgeState & { error?: string };
        if (r.ok) show(d); else say(d.error ?? `HTTP ${r.status}`, true);
      } catch { say(UNREACHABLE, true); }
      buttons.forEach((x) => { x.disabled = false; });
    });
  }
}
