// "Running now" and its logs.
import { csrfToken, getJson } from "../../api/client";
import type { components } from "../../api/schema";
import { el, meta } from "../../dom";
import { elapsed } from "../../format";
import { LogView } from "../../log";
import { subscribe } from "../../stream";
import { showHome } from "../home";
import { showLimit } from "../own";
import { showForge } from "./forge";
import { link, note } from "./parts";

type LiveItem = components["schemas"]["LiveItem"];
interface Live {
  items: LiveItem[];
  queued: number;
  activity: string;
}

export class LiveSection {
  readonly root: HTMLElement;
  private readonly list = el("div", { class: "live-list" });
  private readonly queued = el("span", { class: "queued" });
  private readonly open = new Map<string, LogView>();
  private hero: HTMLElement | undefined;

  constructor(items: LiveItem[], queued: number) {
    this.root = el("section", { id: "live", class: "sec-live" },
      el("div", { class: "section-head" }, el("h2", { text: "Running now" }),
        note(this.queued, " ", link("/taken#nieuw", "Send task"))), this.list);
    this.render(items, queued);
  }

  start(hero: HTMLElement): void {
    this.hero = hero;
    // The overview's one stream (docs/dashboard.md, "Push streams"): the state at once, then one event per change.
    subscribe({
      url: "/api/stream/overview",
      on: {
        state: (d) => { this.show(d as Live, hero); showLimit(d); showForge(d); },
        home: showHome, // the Home card's state: it has no stream of its own, the tab holds one
      },
    });
    setInterval(() => {
      for (const node of this.list.querySelectorAll<HTMLElement>(".live-item")) {
        const e = node.querySelector(".elapsed");
        if (e) e.textContent = elapsed(node.dataset.started ?? "");
      }
    }, 1000);
  }

  private show(data: Live, hero: HTMLElement): void {
    this.render(data.items, data.queued);
    const activity = document.getElementById("activity");
    if (activity) activity.textContent = data.activity;
    // The scanner under the status sentence runs faster while something is running.
    hero.classList.toggle("busy", data.items.length > 0);
  }

  private cancelForm(url: string | null): HTMLElement {
    // Not everything can be cancelled from here: forge has its own Start/Stop.
    if (!url) return el("span", { class: "note", text: "own service: see Forge below" });
    const form = el("form", { method: "post", action: url }, el("input", { type: "hidden", name: "csrf", value: "" }),
      el("button", { class: "linkbtn danger", text: "Cancel" }));
    void csrfToken().then((t) => form.querySelector("input")?.setAttribute("value", t));
    return form;
  }

  private row(it: LiveItem): HTMLElement {
    const toggle = el("button", { class: "linkbtn", type: "button", "aria-expanded": "false", text: "Show log" });
    const node = el("div", { class: "live-item", "data-key": it.key, "data-started": it.started },
      el("span", { class: "pulse", "aria-hidden": "true" }),
      el("div", {},
        el("div", { class: "row-title" }, link(it.url, it.title), el("span", { text: it.what })),
        meta(it.repo, it.model, el("span", {}, "running for ", el("span", { class: "elapsed", text: elapsed(it.started) }))),
        el("div", { class: "live-actions" }, toggle, this.cancelForm(it.cancel))));
    toggle.addEventListener("click", () => {
      const shown = this.open.get(it.key);
      if (shown) {
        shown.stop();
        this.open.delete(it.key);
        node.querySelector(".log")?.remove();
        toggle.textContent = "Show log";
        toggle.setAttribute("aria-expanded", "false");
      } else {
        const box = el("div", { class: "log", role: "log", "aria-live": "polite" });
        node.append(box);
        // While a log is open its stream is the tab's one stream; the list is current again when the log is closed
        // and the overview stream reconnects, or when the log is done.
        const view = new LogView(it.key, box, () => void getJson<Live>("/api/live").then((d) => this.hero && this.show(d, this.hero)));
        this.open.set(it.key, view);
        view.start();
        toggle.textContent = "Hide log";
        toggle.setAttribute("aria-expanded", "true");
      }
    });
    return node;
  }

  render(items: LiveItem[], queued: number): void {
    const keep = new Set(items.map((i) => i.key));
    for (const [key, view] of this.open) if (!keep.has(key)) { view.stop(); this.open.delete(key); }
    const nodes = items.map((it) => {
      const existing = this.list.querySelector<HTMLElement>(`[data-key="${it.key}"]`);
      if (!existing) return this.row(it);
      const e = existing.querySelector(".elapsed");
      if (e) e.textContent = elapsed(it.started);
      // What an agent does changes while it runs (forge: its last log line).
      const what = existing.querySelector(".row-title span");
      if (what) what.textContent = it.what;
      return existing;
    });
    this.list.querySelector(".empty")?.remove();
    // Only move what changed: a node taken out and put back (replaceChildren) loses the scroll position of its log.
    for (const n of [...this.list.children]) if (!nodes.includes(n as HTMLElement)) n.remove();
    nodes.forEach((n, i) => { if (this.list.children[i] !== n) this.list.insertBefore(n, this.list.children[i] ?? null); });
    if (!items.length) {
      this.list.append(el("p", { class: "empty", text: "Nothing running. Tasks and jobs show up here as soon as they start." }));
    }
    this.queued.textContent = queued ? `${queued} queued` : "";
  }
}
