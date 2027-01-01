// Presence checks for every page tab and one task page (H-029): the page shows its main heading, the section
// navigation is there, and the stylesheet and font load without a 404. Nothing asserts position, size, styling or
// pixels, so a deliberate layout change does not break them. The API is mocked with fixtures (fixtures.ts) and the
// clock is pinned.
import { expect, test, type Page } from "@playwright/test";
import { API, LOG, NOW } from "./fixtures";

// `heading` is the expected h1 (a string is an exact name, a RegExp a match).
const PAGES: { name: string; path: string; heading: string | RegExp; sections?: string[] }[] = [
  { name: "overview", path: "/", heading: /\S/, sections: ["Jobs", "Services", "Health", "Home", "Kitt voice"] },
  { name: "jobs", path: "/jobs", heading: "Jobs" },
  { name: "tasks", path: "/taken", heading: "Tasks" },
  { name: "briefs", path: "/briefs", heading: "Briefs" },
  { name: "memory", path: "/memory", heading: "Memory" },
  { name: "search", path: "/search", heading: "Search" },
  { name: "skills", path: "/skills", heading: "Skills" },
  { name: "ssh", path: "/ssh", heading: "SSH" },
  { name: "task", path: "/task/270", heading: /\S/ },
];

/** Mock the API; returns the paths that were asked for but have no fixture. */
async function mockApi(page: Page): Promise<string[]> {
  const unmocked: string[] = [];
  await page.route("**/api/**", async (route) => {
    const url = new URL(route.request().url());
    // A fulfilled route sends one body and ends, so a stream here is a short one; the live tests use mock-server.ts.
    if (url.pathname.startsWith("/api/stream/log/")) {
      const sse = (event: string, data: object): string => `id: ${LOG.next}\nevent: ${event}\ndata: ${JSON.stringify(data)}\n\n`;
      return route.fulfill({ contentType: "text/event-stream",
        body: sse("lines", { lines: LOG.lines, next: LOG.next }) + sse("done", { next: LOG.next, done: true, detail: null }) });
    }
    if (url.pathname === "/api/stream/overview") {
      return route.fulfill({ contentType: "text/event-stream", body: `event: state\ndata: ${JSON.stringify(API["/api/live"])}\n\nevent: home\ndata: ${JSON.stringify(API["/api/home/state"])}\n\n` });
    }
    const pageStream = /^\/api\/stream\/(tasks|jobs|briefs)$/.exec(url.pathname)?.[1];
    if (pageStream) {
      const api = pageStream === "jobs" ? "/api/jobs-page" : `/api/${pageStream}`;
      return route.fulfill({ contentType: "text/event-stream", body: `event: state\ndata: ${JSON.stringify(API[api])}\n\n` });
    }
    const body = API[url.pathname];
    if (body === undefined) {
      unmocked.push(url.pathname);
      return route.fulfill({ status: 500, json: { error: "no fixture" } });
    }
    return route.fulfill({ json: body });
  });
  return unmocked;
}

for (const { name, path, heading, sections } of PAGES) {
  test(`${name} shows its expected sections`, async ({ page }) => {
    await page.clock.setFixedTime(new Date(NOW));
    const unmocked = await mockApi(page);
    const assets: { status: number; type: string }[] = [];
    page.on("response", (r) => {
      const type = r.request().resourceType();
      if (type === "stylesheet" || type === "font") assets.push({ status: r.status(), type });
    });

    await page.goto(path);
    await expect(page.getByRole("heading", { level: 1, name: heading }).first()).toBeVisible();
    await expect(page.getByRole("navigation", { name: "Sections" })).toBeVisible();
    for (const section of sections ?? []) {
      await expect(page.getByRole("heading", { level: 2, name: section, exact: true }).first()).toBeVisible();
    }
    await page.waitForLoadState("networkidle");

    expect(unmocked, "API paths without a fixture").toEqual([]);
    expect(assets.filter((a) => a.status >= 400), "stylesheet or font failed to load").toEqual([]);
    expect(assets.some((a) => a.type === "stylesheet"), "the page loaded a stylesheet").toBe(true);
  });
}

test("the Kitt voice section has both switches and at least 3 voices with a sample", async ({ page }) => {
  await page.clock.setFixedTime(new Date(NOW));
  await mockApi(page);
  const chosen: string[] = [];
  await page.route("**/api/voice/choose", async (route) => {
    chosen.push(route.request().postData() ?? "");
    await route.fulfill({ json: { ...(API["/api/voice"] as object), chosen: { en: "en_GB-alan-medium", nl: "nl_NL-pim-medium" } } });
  });
  await page.goto("/");
  const section = page.locator("#kitt-voice");
  await expect(section.locator("#switch-kitt_voice")).toHaveText("On");
  await expect(section.locator("#switch-kitt_voice_approve")).toHaveText("Off");
  await expect(page.locator("#kitt #switch-kitt_speaks")).toHaveText("On");
  await expect(page.locator("#kitt #switch-kitt_run_work")).toHaveText("On");
  await expect(page.locator("#kitt-acts #switch-kitt_acts")).toHaveText("Off");
  await expect(section.getByRole("button", { name: /Play a sample of/ })).toHaveCount(4);
  await expect(section.getByRole("radiogroup")).toHaveCount(2);  // one choice per language
  await section.getByRole("radio").nth(2).check();
  await expect.poll(() => chosen.length).toBe(1);
  expect(chosen[0]).toContain("voice=en_GB-alan-medium");
  await expect(section.getByRole("radio", { checked: true })).toHaveCount(2);
  await expect(section.getByRole("radio").nth(2)).toBeFocused();  // the list is not built again under the user
});

// A backend that runs an older jar than the page (its restart postponed by scripts/27-backend.sh while a task runs) sends
// an overview without the newest sections. Only those cards say so; the rest of the page still loads.
test("the overview still loads when the backend lacks a newer section, with a warning in that card", async ({ page }) => {
  await page.clock.setFixedTime(new Date(NOW));
  await mockApi(page);
  const { kitt_memory: _dropped, ...older } = API["/api/overview"] as Record<string, unknown>;
  await page.route("**/api/overview", (route) => route.fulfill({ json: older }));
  const errors: string[] = [];
  page.on("pageerror", (e) => errors.push(e.message));

  await page.goto("/");
  for (const section of ["Jobs", "Services", "Health", "Kitt voice"]) {
    await expect(page.getByRole("heading", { level: 2, name: section, exact: true }).first()).toBeVisible();
  }
  const unloaded = page.locator("section.card-unloaded");
  await expect(unloaded).toHaveCount(1);
  await expect(unloaded.getByRole("heading", { level: 2 })).toHaveText("Kitt conversations");
  await expect(unloaded.getByRole("status")).toContainText("Not loaded yet");
  await expect(page.getByText("Could not load the page")).toHaveCount(0);
  expect(errors).toEqual([]);
});
