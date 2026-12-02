// The home card on the Overview (H-019): Home Assistant reachable or not, lights on, the items ticked "on the card"
// with their toggle or start button, the per-client home switches and edit mode. All of it goes through the box's
// home API (/api/home/*, docs/home.md) as the client "homelab"; nothing here needs kitt or Discord.
import { csrfToken, getJson } from "../api/client";
import { el, type Child } from "../dom";

const CLIENT = "homelab";
const CLIENTS: [string, string][] = [["kitt", "kitt"], ["homelab", "The homelab page"], ["discord", "Discord"]];

interface Item {
  id: string; name: string; kind: string; area: string; card: boolean; state: string; available: boolean;
  on?: boolean; unit?: string;
}
interface HomeState {
  reachable: boolean; lights_on: number; unavailable: string[]; items: Item[]; home_control: boolean;
  home_control_message?: string;
}
interface EditItem { id: string; name?: string; kind: string; shown: boolean; card: boolean; missing?: boolean }
interface Edit {
  reachable: boolean; areas: { area: string; items: EditItem[] }[]; missing: EditItem[];
  clients: Record<string, { switch: boolean; home_control: boolean }>;
}

/**
 * The overview's stream delivers the card's state as its `home` event (docs/dashboard.md, "Push streams"): the overview
 * passes each one here. The newest is kept for a card that is built after it arrived.
 */
export const showHome = (data: unknown): void => {
  latest = data as HomeState | { error: string };
  paint?.(latest);
};
let latest: HomeState | { error: string } | undefined;
let paint: ((s: HomeState | { error: string }) => void) | undefined;

const note = (text: string): HTMLElement => el("p", { class: "note", text });

async function post(path: string, body: Record<string, unknown>): Promise<{ ok: boolean; error: string }> {
  const r = await fetch(path, {
    method: "POST", cache: "no-store",
    headers: { "Content-Type": "application/json", "X-CSRF-Token": await csrfToken() },
    body: JSON.stringify({ client: CLIENT, ...body }),
  });
  const d = (await r.json().catch(() => ({}))) as { error?: string };
  return { ok: r.ok, error: d.error ?? `HTTP ${r.status}` };
}

export function homeCard(haLink: string | undefined): HTMLElement {
  const status = el("p", { class: "note", role: "status", text: "Checking Home Assistant..." });
  const list = el("div", { class: "home-items" });
  const message = el("p", { class: "note error", role: "status" });
  const switches = el("div", { class: "home-switches" });
  const edit = el("div", { class: "home-edit" });
  const editBtn = el("button", { type: "button", class: "ghost", "aria-expanded": "false", text: "Edit" });
  const link = haLink ? [" ", el("a", { href: haLink, text: "Home Assistant" })] : [];
  const root = el("section", { id: "home", class: "sec-home" },
    el("div", { class: "section-head" }, el("h2", { text: "Home" }), el("p", { class: "note" }, "Home Assistant", ...link)),
    status, message, list, el("div", { class: "home-actions" }, editBtn), edit, switches);

  const say = (t: string): void => { message.textContent = t; };
  const act = async (item: string, action: string): Promise<void> => {
    try {
      const r = await post("/api/home/action", { item, action });
      say(r.ok ? "" : r.error);
    } catch { say("The box is not reachable."); }
  };

  const row = (it: Item, control: boolean): HTMLElement => {
    const buttons: Child[] = [];
    const btn = (text: string, action: string, cls = ""): HTMLElement => {
      const b = el("button", { type: "button", ...(cls ? { class: cls } : {}), text });
      if (!control || !it.available) b.setAttribute("disabled", "");
      if (!control) b.setAttribute("title", "Home control is off");
      b.addEventListener("click", () => void act(it.id, action));
      return b;
    };
    if (it.kind === "scene") buttons.push(btn("Start", "start"));
    else if (it.kind === "sensor") buttons.push(el("span", { class: "home-value", text: `${it.state}${it.unit ? ` ${it.unit}` : ""}` }));
    else buttons.push(it.on ? btn("On", "off") : btn("Off", "on", "ghost"));
    return el("div", { class: `home-item${it.available ? "" : " unavailable"}`, "data-id": it.id },
      el("span", { class: "home-name", text: it.name }),
      it.available ? null : el("span", { class: "note", text: "unavailable" }), ...buttons);
  };

  const render = (s: HomeState | { error: string }): void => {
    if ("error" in s) {
      status.textContent = `Home is not available: ${s.error}`;
      status.classList.add("error");
      list.replaceChildren();
      return;
    }
    if (!s.reachable) {
      status.textContent = "Home Assistant is not reachable.";
      status.classList.add("error");
      list.replaceChildren();
      return;
    }
    status.classList.remove("error");
    status.textContent = `Home Assistant is reachable. ${s.lights_on} light${s.lights_on === 1 ? "" : "s"} on.` +
      (s.unavailable.length ? ` ${s.unavailable.length} unavailable.` : "");
    // The control message says why the buttons do nothing; the state itself is still shown.
    if (!s.home_control && !message.textContent) say(s.home_control_message ?? "Home control is off.");
    else if (s.home_control && message.textContent === (s.home_control_message ?? "Home control is off.")) say("");
    const shown = s.items.filter((i) => i.card);
    list.replaceChildren(...(shown.length ? shown.map((i) => row(i, s.home_control))
      : [note("Nothing on the card yet. Use Edit to tick items.")]));
  };

  // The card is on the overview, whose one stream (src/stream.ts: a tab holds one) carries the card's state as `home`
  // events: one on every connect and one on every change, so the card needs no stream and no re-read of its own.
  paint = render;
  if (latest) render(latest);

  // Edit mode: everything Home Assistant knows of the five kinds, by area, with the two ticks; and the switches.
  const tick = (label: string, on: boolean, change: (v: boolean) => Promise<void>): HTMLElement => {
    const box = el("input", { type: "checkbox", ...(on ? { checked: "" } : {}) }) as HTMLInputElement;
    box.checked = on;
    box.addEventListener("change", () => { box.disabled = true; void change(box.checked).finally(() => { box.disabled = false; }); });
    return el("label", { class: "tick" }, box, ` ${label}`);
  };
  const editRow = (it: EditItem, reload: () => Promise<void>): HTMLElement => {
    const save = (shown: boolean, card: boolean) => async (): Promise<void> => {
      const r = await post("/api/home/pick", { item: it.id, shown, card });
      if (!r.ok) say(r.error);
      await reload();
    };
    return el("div", { class: `home-edit-row${it.missing ? " missing" : ""}` },
      el("span", { class: "home-name", text: `${it.name ?? it.id} (${it.kind})` }),
      it.missing ? el("span", { class: "note", text: "missing: Home Assistant no longer knows this" }) : null,
      tick("shown", it.shown, async (v) => save(v, v ? it.card : false)()),
      tick("on the card", it.card, async (v) => save(v || it.shown, v)()));
  };
  const switchRow = (name: string, title: string, c: { switch: boolean; home_control: boolean } | undefined,
    reload: () => Promise<void>): HTMLElement => {
    if (!c) return el("div", { class: "switch-row" }, el("strong", { text: title }), " ", el("span", { class: "note", text: "not configured" }));
    const configOff = c.switch && !c.home_control;
    const b = el("button", c.switch ? { type: "button", class: "ghost", text: "Switch off" } : { type: "button", text: "Switch on" });
    b.addEventListener("click", async () => {
      b.setAttribute("disabled", "");
      const r = await post("/api/home/switch", { client: name, on: !c.switch }).catch(() => ({ ok: false, error: "The box is not reachable." }));
      if (!r.ok) say(r.error);
      await reload();
    });
    return el("div", { class: "switch-row" },
      el("div", {}, el("strong", { text: title }), " ", el("span", { class: "note", text: "home control" }), el("br"),
        el("span", { id: `home-switch-${name}`, role: "status", text: c.home_control ? "On" : "Off" }),
        configOff ? el("span", { class: "note", text: " (off in config/clients.json)" }) : null),
      b);
  };
  const load = async (): Promise<void> => {
    const e = await getJson<Edit>(`/api/home/items?client=${CLIENT}`);
    switches.replaceChildren(el("h3", { text: "Home control per client" }),
      ...CLIENTS.map(([n, t]) => switchRow(n, t, e.clients[n], load)));
    if (editBtn.getAttribute("aria-expanded") !== "true") return;
    if (!e.reachable) { edit.replaceChildren(note("Home Assistant is not reachable: nothing to pick from.")); return; }
    edit.replaceChildren(
      note("Tick what may be used (shown) and what goes on this card. Only ticked items appear in clients and can be acted on."),
      ...e.areas.flatMap((a) => [el("h3", { text: a.area || "No area" }), ...a.items.map((i) => editRow(i, load))]),
      ...(e.missing.length ? [el("h3", { text: "Missing" }), ...e.missing.map((i) => editRow(i, load))] : []));
  };
  editBtn.addEventListener("click", () => {
    const open = editBtn.getAttribute("aria-expanded") !== "true";
    editBtn.setAttribute("aria-expanded", String(open));
    editBtn.textContent = open ? "Done" : "Edit";
    if (open) void load().catch(() => say("Could not load the list."));
    else edit.replaceChildren();
  });
  void load().catch(() => say("Could not load the home settings."));
  return root;
}
