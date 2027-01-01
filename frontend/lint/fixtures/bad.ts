import { el } from "../../src/dom";

const unused = 1;
export const page = [
  el("textarea", { name: "text", placeholder: "For example: at 8:00" }), // control-label
  el("select", {}), // control-label
  el("button", { class: "small" }), // element-name
  el("a", { href: "/" }), // element-name
  el("img", { src: "/x.png" }), // element-name
  el("p", { role: "statsu" }), // valid-aria
  el("p", { "aria-lable": "x" }), // valid-aria
  el("p", { tabindex: "3" }), // valid-aria
];
