// Forge (H-015): state, Start and Stop. Talks to the inbox only (/api/forge*), which calls forge.
import { postForm } from "../../api/client";
import { el } from "../../dom";
import { link, note } from "./parts";

export function forge(address: string): HTMLElement {
  const page = /^https?:\/\//.test(address) ? [" ", link(address, "Forge page")] : [];
  return el("section", { id: "forge", class: "sec-forge" },
    el("div", { class: "section-head" }, el("h2", { text: "Forge" }), note("autopilot", ...page)),
    el("p", { id: "forge-status", class: "note", role: "status", text: "Checking forge..." }),
    el("div", { class: "forge-actions" },
      el("button", { type: "button", "data-forge": "start", text: "Start" }), " ",
      el("button", { type: "button", class: "ghost", "data-forge": "stop", text: "Stop" })));
}

export function forgeControls(): void {
  const status = document.getElementById("forge-status");
  const buttons = document.querySelectorAll<HTMLButtonElement>("#forge button[data-forge]");
  if (!status) return;
  const show = (d: { running: boolean; step?: string; project?: string }): void => {
    status.classList.remove("error");
    status.textContent = d.running ? `Running${d.step ? `: ${d.step}` : ""}${d.project ? ` (${d.project})` : ""}` : "Stopped";
  };
  const fail = (text: string): void => { status.classList.add("error"); status.textContent = text; };
  const handle = async (r: Response): Promise<void> => {
    const d = await r.json() as { error?: string; running: boolean; step?: string; project?: string };
    if (r.ok) show(d); else fail(d.error ?? `HTTP ${r.status}`);
  };
  const refresh = async (): Promise<void> => {
    try { await handle(await fetch("/api/forge", { cache: "no-store" })); } catch { fail("Forge is not reachable."); }
  };
  for (const b of buttons) {
    b.addEventListener("click", async () => {
      buttons.forEach((x) => { x.disabled = true; });
      try { await handle(await postForm(`/api/forge/${b.dataset.forge}`)); } catch { fail("Forge is not reachable."); }
      buttons.forEach((x) => { x.disabled = false; });
    });
  }
  void refresh();
  // Polling on purpose: push is not possible yet because Forge has no push endpoint; a later brief removes this timer.
  setInterval(() => void refresh(), 10000);
}
