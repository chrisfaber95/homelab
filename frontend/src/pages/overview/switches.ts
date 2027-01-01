// The on/off form of the switches on the Discord and Kitt cards.
import { el } from "../../dom";

export function switchForm(name: string, on: boolean, csrf: string): HTMLElement {
  return el("form", { method: "post", action: `/discord/${name}/${on ? "off" : "on"}` },
    el("input", { type: "hidden", name: "csrf", value: csrf }),
    el("button", on ? { class: "ghost", text: "Switch off" } : { text: "Switch on" }));
}
