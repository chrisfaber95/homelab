// Visual baseline of every page tab and one task page (H-029): a screenshot at 390 and 1280 px wide, and the browser's
// network log, which must not hold a 404 for a stylesheet or a font. The API is mocked with fixtures (fixtures.ts),
// the clock is pinned and animations are switched off for the screenshot, so a run is stable.
import { expect, test, type Page } from "@playwright/test";
import { API, LOG, NOW } from "./fixtures";

const PAGES = [
  { name: "overview", path: "/" }, { name: "jobs", path: "/jobs" }, { name: "tasks", path: "/taken" },
  { name: "briefs", path: "/briefs" }, { name: "memory", path: "/memory" }, { name: "search", path: "/search" },
  { name: "skills", path: "/skills" }, { name: "ssh", path: "/ssh" }, { name: "task", path: "/task/270" },
];
const WIDTHS = [390, 1280];

/** Mock the API; returns the paths that were asked for but have no fixture. */
async function mockApi(page: Page): Promise<string[]> {
  const unmocked: string[] = [];
  await page.route("**/api/**", async (route) => {
    const url = new URL(route.request().url());
    if (url.pathname.startsWith("/api/log/")) return route.fulfill({ json: LOG });
    const body = API[url.pathname];
    if (body === undefined) {
      unmocked.push(url.pathname);
      return route.fulfill({ status: 500, json: { error: "no fixture" } });
    }
    return route.fulfill({ json: body });
  });
  return unmocked;
}

for (const { name, path } of PAGES) {
  for (const width of WIDTHS) {
    test(`${name} at ${width}px`, async ({ page }) => {
      await page.setViewportSize({ width, height: 900 });
      await page.clock.setFixedTime(new Date(NOW));
      const unmocked = await mockApi(page);

      // The network log: every response, and every request that failed outright.
      const log: { url: string; status: number; type: string }[] = [];
      page.on("response", (r) => log.push({ url: r.url(), status: r.status(), type: r.request().resourceType() }));
      const failed: string[] = [];
      page.on("requestfailed", (r) => { if (["stylesheet", "font"].includes(r.resourceType())) failed.push(r.url()); });

      await page.goto(path);
      await page.locator("main h1").first().waitFor();
      await page.waitForLoadState("networkidle");
      await page.evaluate(() => document.fonts.ready);

      expect(unmocked, "API paths without a fixture").toEqual([]);
      const assets = log.filter((e) => e.type === "stylesheet" || e.type === "font");
      expect(assets.filter((e) => e.status === 404), "404 for a stylesheet or font").toEqual([]);
      expect(failed, "stylesheet or font request failed").toEqual([]);
      expect(assets.some((e) => e.type === "stylesheet"), "the page loaded a stylesheet").toBe(true);
      expect(assets.some((e) => e.type === "font"), "the page loaded a font").toBe(true);

      await expect(page).toHaveScreenshot(`${name}-${width}.png`, { fullPage: true });
    });
  }
}
