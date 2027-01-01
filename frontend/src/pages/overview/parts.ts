// The small building blocks the overview's cards share.
import { el, type Child } from "../../dom";
import { dayTime } from "../../format";

export const section = (cls: string, head: Child[], ...body: Child[]): HTMLElement =>
  el("section", { class: cls }, el("div", { class: "section-head" }, ...head), ...body);
export const note = (...kids: Child[]): HTMLElement => el("p", { class: "note" }, ...kids);
export const link = (href: string, text: string): HTMLElement => el("a", { href, text });
export const when = (iso: string | null | undefined, tz: string): string => (iso ? dayTime(new Date(iso), tz) : "-");
