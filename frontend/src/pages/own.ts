// Kitt's own actions (H-036): the switch "Kitt acts on its own" (off by default, nothing turns it on but this button) and
// the short first-time setup: which Home Assistant entities mean "Chris is home" and what "after dark" means. Data from
// GET /api/own and /api/own/candidates; the setup posts to /api/own/setup (docs/dashboard.md, "Kitt acts on its own").
import { csrfToken, getJson } from "../api/client";
import { el } from "../dom";

interface Own {
  switch: boolean; enabled: boolean; presence_entities: string[]; setup_done: boolean;
  dark: { mode: "sunset" | "time"; time: string };
  usage_limit: UsageLimit;
}
/** What the box knows of the Claude usage limit; "unknown" is not "not reached" (docs/inbox-backend.md). */
export interface UsageLimit { state: "reached" | "not_reached" | "unknown"; resets_at: string | null }
interface Candidates { reachable: boolean; entities: { id: string; name: string; kind: string; state: string }[] }

export function limitText(limit: UsageLimit): string {
  if (limit.state === "unknown") return "Whether your Claude usage limit is reached is not known; the next time Claude is used will tell.";
  if (limit.state === "not_reached") return "Your Claude usage limit is not reached.";
  const back = limit.resets_at ? `; it resets at ${new Date(limit.resets_at).toLocaleString()}` : "";
  return `Your Claude usage limit is reached${back}. Kitt starts no tasks by itself until then, and queued tasks wait.`;
}

/** Shows the pushed limit in the card: the overview's stream carries it as `usage_limit` in every state. */
export function showLimit(live: unknown): void {
  const limit = (live as { usage_limit?: UsageLimit }).usage_limit;
  const line = document.getElementById("usage-limit");
  if (line && limit) line.textContent = limitText(limit);
}

export function ownActions(on: boolean, csrf: string): HTMLElement {
  const status = el("p", { id: "usage-limit", class: "note", role: "status" });
  const setup = el("div", { class: "own-setup" });
  const form = el("form", { method: "post", action: `/discord/kitt_acts/${on ? "off" : "on"}` },
    el("input", { type: "hidden", name: "csrf", value: csrf }),
    el("button", on ? { class: "ghost", text: "Switch off" } : { text: "Switch on" }));
  const root = el("section", { id: "kitt-acts", class: "sec-discord" },
    el("div", { class: "section-head" }, el("h2", { text: "Kitt acts on its own" }), el("p", { class: "note", text: "off until you turn it on here" })),
    el("div", { class: "switch-row" },
      el("div", {}, el("strong", { text: "Kitt acts on its own" }), " ",
        el("span", { class: "note", text: "on: kitt does what you always said yes to and tells you afterwards; off: it acts on nothing by itself and keeps what it learned" }),
        el("br"), el("span", { id: "switch-kitt_acts", role: "status", text: on ? "On" : "Off" })),
      form),
    status, setup);

  const load = async (): Promise<void> => {
    const [own, cand] = await Promise.all([getJson<Own>("/api/own"), getJson<Candidates>("/api/own/candidates")]);
    status.textContent = limitText(own.usage_limit);
    const ids = new Set(own.presence_entities);
    // entities already chosen but no longer offered stay in the list, so saving does not drop them silently
    const shown = [...cand.entities, ...own.presence_entities.filter((id) => !cand.entities.some((e) => e.id === id))
      .map((id) => ({ id, name: id, kind: id.split(".")[0] ?? "", state: "unknown" }))];
    const boxes = shown.map((e) => {
      const box = el("input", { type: "checkbox", value: e.id }) as HTMLInputElement;
      box.checked = ids.has(e.id);
      return { box, label: el("label", { class: "tick" }, box, ` ${e.name} (${e.kind}, ${e.state})`) };
    });
    const mode = el("select", { "aria-label": "After dark starts" }, el("option", { value: "sunset", text: "after sunset" }), el("option", { value: "time", text: "from a set time" })) as HTMLSelectElement;
    mode.value = own.dark.mode;
    const time = el("input", { type: "time", value: own.dark.time, "aria-label": "Time after dark starts" }) as HTMLInputElement;
    time.value = own.dark.time;
    const sync = (): void => { time.disabled = mode.value !== "time"; };
    mode.addEventListener("change", sync);
    sync();
    const msg = el("p", { class: "note", role: "status" });
    const save = el("button", { type: "button", text: own.setup_done ? "Save" : "Save setup" });
    save.addEventListener("click", async () => {
      const presence = boxes.filter((b) => b.box.checked).map((b) => b.box.value);
      if (!presence.length) { msg.textContent = "Pick at least one entity that means you are home."; return; }
      save.setAttribute("disabled", "");
      const r = await fetch("/api/own/setup", {
        method: "POST", cache: "no-store",
        headers: { "Content-Type": "application/json", "X-CSRF-Token": await csrfToken() },
        body: JSON.stringify({ presence_entities: presence, dark_mode: mode.value, ...(mode.value === "time" ? { dark_time: time.value } : {}) }),
      }).catch(() => null);
      const d = (await r?.json().catch(() => ({}))) as { error?: string } | undefined;
      msg.textContent = r?.ok ? "Saved." : d?.error ?? "The box is not reachable.";
      save.removeAttribute("disabled");
    });
    setup.replaceChildren(
      el("h3", { text: own.setup_done ? "Setup" : "First-time setup" }),
      el("p", { class: "note", text: "Which entities mean you are home?" }),
      cand.reachable ? (boxes.length ? el("div", {}, ...boxes.map((b) => b.label)) : el("p", { class: "note", text: "Home Assistant offers no person or presence entities." }))
        : el("p", { class: "note", text: "Home Assistant is not reachable: nothing to pick from." }),
      el("p", { class: "note", text: "What does \"after dark\" mean?" }), el("div", {}, mode, " ", time), save, msg);
  };
  void load().catch(() => { status.textContent = "Could not load kitt's own-actions settings."; });
  return root;
}
