import { el } from "../../src/dom";

const q = el("textarea", { id: "q" });
const box = el("input", { type: "checkbox" }) as HTMLInputElement;
export const page = [
  el("label", { for: "q", text: "Question" }), q,
  el("label", {}, box, " Hard question"),
  el("input", { type: "hidden", name: "csrf" }),
  el("select", { "aria-label": "Kind" }),
  el("button", { text: "Send" }), el("button", {}, "Send"), el("a", { href: "/", text: "Home" }),
  el("img", { src: "/x.png", alt: "" }),
  el("p", { role: "status", "aria-live": "polite", tabindex: "0" }),
];
