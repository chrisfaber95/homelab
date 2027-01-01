// The voice picker of the Kitt voice section (H-033): the English and Dutch voices of the voice service, a sample of each
// to play, and one choice per language that kitt speaks with (H-035). Data from GET /api/voice; the choice posts to /api/voice/choose and is used by the next
// voice turn. The switches next to it are the page's ordinary switch forms (overview.ts).
import { getJson, postForm } from "../api/client";
import type { components } from "../api/schema";
import { el } from "../dom";

type VoiceState = components["schemas"]["VoiceState"];

export function voicePicker(): HTMLElement {
  const list = el("div", { class: "voice-list" });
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
  // After a choice only the marks change: the list stays, so the chosen button keeps the keyboard focus.
  const mark = (d: VoiceState): void => {
    status.classList.remove("error");
    status.textContent = "";
    const chosen: Array<string | null | undefined> = [d.chosen.en, d.chosen.nl];
    for (const radio of list.querySelectorAll<HTMLInputElement>("input[type=radio]")) radio.checked = chosen.includes(radio.value);
  };
  const show = (d: VoiceState): void => {
    status.classList.remove("error");
    if (!d.reachable) {
      list.replaceChildren();
      fail(d.error ?? "The voice service is not reachable.");
      return;
    }
    status.textContent = "";
    const groups: Array<[string, string]> = [["en", "English"], ["nl", "Dutch"]];
    list.replaceChildren(...groups.flatMap(([lang, title]) => {
      const mine = d.voices.filter((v) => v.language.startsWith(lang));
      if (mine.length === 0) return [];
      const rows = mine.map((v) => {
        const radio = el("input", { type: "radio", name: `kitt-voice-${lang}`, value: v.id, id: `voice-${v.id}` }) as HTMLInputElement;
        radio.checked = v.id === d.chosen[lang as "en" | "nl"];
        radio.addEventListener("change", async () => {
          try {
            const r = await postForm("/api/voice/choose", { voice: v.id });
            const body = await r.json() as VoiceState & { error?: string };
            if (r.ok && body.reachable) mark(body); else if (r.ok) show(body); else fail(body.error ?? `HTTP ${r.status}`);
          } catch { fail("Could not save the choice."); }
        });
        const sample = el("button", { type: "button", class: "ghost", text: "Play sample", "aria-label": `Play a sample of ${v.name}` }) as HTMLButtonElement;
        sample.addEventListener("click", () => play(v.sample_url, sample));
        return el("div", { class: "switch-row" },
          el("label", { for: radio.id }, radio, " ", el("strong", { text: v.name }), " ", el("span", { class: "note", text: v.description })),
          sample);
      });
      return [el("div", { class: "voice-group", role: "radiogroup", "aria-label": `${title} voice for kitt` },
        el("em", { class: "note", text: `${title} voice` }), ...rows)];
    }));
  };
  const load = async (): Promise<void> => {
    try { show(await getJson<VoiceState>("/api/voice")); } catch { fail("Could not load the voices."); }
  };
  void load();
  return el("div", { id: "kitt-voices" }, el("strong", { text: "Voice" }), " ",
    el("span", { class: "note", text: "what kitt sounds like in English and in Dutch; the next speech uses your choices" }), list, status);
}
