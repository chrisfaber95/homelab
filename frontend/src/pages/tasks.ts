// The Tasks page ("/taken"): the new-task form, the queue and the history. Data from GET /api/tasks.
import { csrfToken, getJson } from "../api/client";
import type { components } from "../api/schema";
import { el, listEnd, meta, reconcile, type Child } from "../dom";
import { shortDate } from "../format";
import { subscribe } from "../stream";

type TaskList = components["schemas"]["TaskList"];
type TaskRow = components["schemas"]["TaskRow"];

const capitalize = (s: string): string => s.charAt(0).toUpperCase() + s.slice(1).toLowerCase();
const stamp = (iso: string, tz: string): string => shortDate(new Date(iso), tz);

/** One row of a task list; `link` false on the task page itself (the title is then bold, not a link). */
export function taskRow(t: TaskRow, tz: string, link = true): HTMLElement {
  const head = link ? el("a", { href: `/task/${t.id}`, text: t.label }) : el("b", { text: t.label });
  return el("div", { class: "row" },
    el("div", { class: "row-title" }, head, el("span", { class: `st ${t.status}`, text: t.status_text }),
      el("span", { text: t.what })),
    meta(t.repo, t.source ? `via ${capitalize(t.source)}` : "", `created ${stamp(t.created, tz)}`,
      t.ended ? `done ${stamp(t.ended, tz)}` : "", t.pr_url ? el("a", { href: t.pr_url, text: `PR #${t.pr_number}` }) : ""));
}

/** A POST form with the CSRF field; the server answers with a redirect, as it always did. */
export function postFormEl(action: string, csrf: string, inner: Child[], button: string, cls?: string): HTMLElement {
  return el("form", { method: "post", action },
    el("input", { type: "hidden", name: "csrf", value: csrf }), ...inner,
    el("button", cls ? { class: cls, text: button } : { text: button }));
}

export async function renderTasks(main: HTMLElement): Promise<void> {
  const [d, csrf] = await Promise.all([getJson<TaskList>("/api/tasks"), csrfToken()]);
  const form = postFormEl("/tasks", csrf, [
    el("label", { for: "repo", text: "Repo" }),
    el("select", { name: "repo", id: "repo" },
      el("option", { value: d.auto, text: "auto (homelab decides)" }),
      ...d.repos.map((r) => el("option", { value: r, text: r }))),
    el("label", { for: "text", text: "What should Claude do or find out?" }),
    el("textarea", { name: "text", id: "text", required: "" }),
  ], "Send task");
  form.id = "nieuw";
  const queueEnd = listEnd();
  const historyEnd = listEnd();
  main.replaceChildren(el("h1", { text: "Tasks" }), form,
    el("h2", { text: "Now" }), queueEnd, el("h2", { text: "History" }), historyEnd);
  // Push (docs/dashboard.md, "Push streams"): the state at once, then one event per change. Only changed rows are redrawn,
  // so the form's typed text, the scroll position and anything open survive.
  const show = (t: TaskList): void => {
    const row = (r: TaskRow): HTMLElement => taskRow(r, t.timezone);
    reconcile(queueEnd, t.queue, (r) => String(r.id), row, el("p", { class: "empty", text: "Nothing queued." }));
    reconcile(historyEnd, t.history, (r) => String(r.id), row, el("p", { class: "empty", text: "No tasks yet." }));
  };
  show(d);
  subscribe({ url: "/api/stream/tasks", on: { state: (x) => show(x as TaskList) } });
}
