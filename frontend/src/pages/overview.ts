// The Overview page ("/"): the status sentence, what is running, the job timeline, changes, services, switches, a
// week of usage and health. Data from GET /api/overview; "Nu bezig" is refreshed from GET /api/live.
import { csrfToken, getJson } from "../api/client";
import type { components } from "../api/schema";
import { el, type Child } from "../dom";
import { clockTime } from "../format";
import { homeCard } from "./home";
import { ownActions } from "./own";
import { changes } from "./overview/changes";
import { discord } from "./overview/discord";
import { forge, forgeControls } from "./overview/forge";
import { health } from "./overview/health";
import { kitt } from "./overview/kitt";
import { kittMemory } from "./overview/kitt-memory";
import { kittVoice } from "./overview/kitt-voice";
import { LiveSection } from "./overview/live";
import { link, note, section } from "./overview/parts";
import { services } from "./overview/services";
import { timeline } from "./overview/timeline";
import { usage } from "./overview/usage";

type Overview = components["schemas"]["Overview"];

// One card of the overview, built on its own: when the backend's answer lacks what this card needs (a backend that runs
// an older jar than this page, e.g. while its restart is postponed by scripts/27-backend.sh), only this card shows a
// warning and the rest of the page still loads.
function card(title: string, cls: string, build: () => Child | Child[]): Child[] {
  try {
    return [build()].flat();
  } catch (e) {
    console.error(`overview card "${title}" could not be built`, e);
    return [section(`${cls} card-unloaded`, [el("h2", { text: title })],
      el("p", { class: "note st warn", role: "status",
        text: "Not loaded yet: the backend did not send this card's data. It probably still runs an older version than this page (restart pending); reload once it has restarted." }))];
  }
}

export async function renderOverview(main: HTMLElement): Promise<void> {
  const [d, csrf] = await Promise.all([getJson<Overview>("/api/overview"), csrfToken()]);
  const tz = d.status.timezone;
  const live = new LiveSection(d.live.items, d.live.queued);

  const hero = el("section", { class: `hero ${d.status.class}${d.live.items.length ? " busy" : ""}` },
    el("div", { class: "state-label", text: `Status at ${clockTime(new Date(d.status.at), tz)}` }),
    el("h1", { text: d.status.sentence }), el("div", { class: "scanner", "aria-hidden": "true" }),
    el("p", { id: "activity", text: d.status.activity }));
  main.replaceChildren(hero,
    el("div", { class: "grid" },
      el("div", {}, live.root,
        ...card("Jobs", "sec-jobs", () => section("sec-jobs", [el("h2", { text: "Jobs" }), note("Seven days back, 24 hours ahead. ", link("/jobs", "All jobs"))],
          timeline(d.timeline))),
        ...card("Changes on the box", "sec-changes", () => section("sec-changes", [el("h2", { text: "Changes on the box" }), note("the last five, via homelab-admin")],
          ...changes(d.changes, tz)))),
      el("div", {},
        ...card("Services", "sec-services", () => section("sec-services", [el("h2", { text: "Services" }), note("only over Tailscale")], ...services(d.services))),
        ...card("Forge", "sec-forge", () => forge(d.forge_link)),
        ...card("Home", "sec-home", () => homeCard(d.services.find((x) => x.name === "Home Assistant" && /^https?:\/\//.test(x.address))?.address)),
        ...card("Discord", "sec-discord", () => discord(d.switches, csrf)),
        ...card("Kitt", "sec-discord", () => kitt(d.switches, csrf)),
        ...card("Kitt conversations", "sec-discord", () => kittMemory(d.kitt_memory, csrf)),
        ...card("Kitt acts on its own", "sec-discord", () => ownActions(d.switches.kitt_acts, csrf)),
        ...card("Kitt voice", "sec-discord", () => kittVoice(d.switches, csrf)),
        ...card("This week", "sec-week", () => section("sec-week", [el("h2", { text: "This week" }), note("the last 7 days")], ...usage(d.usage))),
        ...card("Health", "sec-health", () => el("section", { class: "sec-health" }, el("h2", { text: "Health" }), ...health(d.health, tz))))));
  live.start(hero);
  forgeControls();
}
