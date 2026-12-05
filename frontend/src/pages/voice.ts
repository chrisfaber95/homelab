// The voice picker of the Kitt voice section (H-033): the English voices of the voice service, a sample of each to play,
// and the choice kitt speaks with. Data from GET /api/voice; the choice posts to /api/voice/choose and is used by the next
// voice turn. The switches next to it are the page's ordinary switch forms (overview.ts).
import { getJson, postForm } from "../api/client";
import type { components } from "../api/schema";
import { el } from "../dom";

type VoiceState = components["schemas"]["VoiceState"];

export function voicePicker(): HTMLElement {
  const list = el("div", { class: "voice-list", role: "radiogroup", "aria-label": "Voice for kitt" });
  const status = el("p", { class: "note", role: "status", text: "Loading voices..." });
  let player: HTMLAudioElement | null = null;

  const fail = (text: string): void => { status.classList.add("error"); status.textContent = text; };
  const play = (url: string, button: HTMLButtonElement): void => {
    player?.pause();
    player = new Audio(url);
    button.disabled = true;
    const done = (): void => { button.disabled = false; };
    player.addEventListener("ended", done);
    player.addEventListener("error", () => { done(); fail("The sample could not be played."); });
    void player.play().catch(() => { done(); fail("The sample could not be played."); });
  };
  const show = (d: VoiceState): void => {
    status.classList.remove("error");
    if (!d.reachable) {
      list.replaceChildren();
      fail(d.error ?? "The voice service is not reachable.");
      return;
    }
    status.textContent = "";
    list.replaceChildren(...d.voices.map((v) => {
      const radio = el("input", { type: "radio", name: "kitt-voice", value: v.id, id: `voice-${v.id}` }) as HTMLInputElement;
      radio.checked = v.id === d.voice;
      radio.addEventListener("change", async () => {
        try {
          const r = await postForm("/api/voice/choose", { voice: v.id });
          const body = await r.json() as VoiceState & { error?: string };
          if (r.ok) show(body); else fail(body.error ?? `HTTP ${r.status}`);
        } catch { fail("Could not save the choice."); }
      });
      const sample = el("button", { type: "button", class: "ghost", text: "Play sample", "aria-label": `Play a sample of ${v.name}` }) as HTMLButtonElement;
      sample.addEventListener("click", () => play(v.sample_url, sample));
      return el("div", { class: "switch-row" },
        el("label", { for: radio.id }, radio, " ", el("strong", { text: v.name }), " ", el("span", { class: "note", text: v.description })),
        sample);
    }));
  };
  const load = async (): Promise<void> => {
    try { show(await getJson<VoiceState>("/api/voice")); } catch { fail("Could not load the voices."); }
  };
  void load();
  return el("div", { id: "kitt-voices" }, el("strong", { text: "Voice" }), " ",
    el("span", { class: "note", text: "what kitt sounds like; the next voice turn uses your choice" }), list, status);
}
