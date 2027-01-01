// The Health card: the checks, the deploys and the backup.
import type { components } from "../../api/schema";
import { el, meta, type Child } from "../../dom";
import { note, when } from "./parts";

type Overview = components["schemas"]["Overview"];

const CHECK_TEXT: Record<string, string> = { OK: "fine", WARN: "attention", FAIL: "fails" };

export function health(h: Overview["health"], tz: string): HTMLElement[] {
  const checks = Object.entries(h.checks).sort(([an, a], [bn, b]) =>
    Number(a.status === "OK") - Number(b.status === "OK") || (an < bn ? -1 : an > bn ? 1 : 0));
  const bad = checks.filter(([, c]) => c.status !== "OK");
  const checkRow = ([name, c]: (typeof checks)[number]): HTMLElement =>
    el("div", { class: "check" },
      el("span", { class: `st ${c.status === "OK" ? "ok" : c.status.toLowerCase()}`, text: CHECK_TEXT[c.status] ?? c.status }),
      el("div", {}, el("b", { text: name }), meta(c.text, c.since ? `since ${when(c.since, tz)}` : "")));
  const out: HTMLElement[] = [note(`${checks.length - bad.length} of ${checks.length} checks fine, last checked ${h.last ? when(h.last, tz) : "never"}. Read only.`)];
  out.push(...bad.map(checkRow));
  if (checks.length) out.push(el("details", {}, el("summary", { text: "All checks" }), ...checks.map(checkRow)));
  const facts: [string, Child[]][] = h.deploys.map((d) => [d.name, [
    el("span", { class: `st ${d.ok ? "ok" : "fail"}`, text: d.ok === null ? "not yet" : d.ok ? "ok" : "failed" }),
    `, ${(d.sha ?? "-").slice(0, 7)}, ${when(d.at, tz)}`,
    ...(d.sync_error ? [el("br"), el("span", { class: "error", text: d.sync_error })] : [])]]);
  const b = h.backup;
  facts.push(["Backup", b ? [el("span", { class: `st ${b.ok ? "ok" : "fail"}`, text: b.ok ? "ok" : "failed" }),
    `, ${when(b.at, tz)}; ${Math.floor(b.free_bytes / 2 ** 30)} GB free (${String(b.free_pct ?? "?")}%)`] : ["none yet"]]);
  out.push(el("h3", { text: "Deploys and backup" }),
    el("dl", { class: "facts" }, ...facts.flatMap(([k, v]) => [el("dt", { text: k }), el("dd", {}, ...v)])));
  return out;
}
