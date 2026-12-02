// Push behaviour of the tasks, jobs and briefs pages (H-031), against the stream-holding mock server: a change shows
// within 2 s, an update keeps scroll position, typed input and the untouched rows (open sections), and a page that was
// disconnected catches up. Real time, as the 2 s are the thing measured.
import { expect, test, type Page } from "@playwright/test";
import { startMock, type MockServer } from "./mock-server";

let mock: MockServer;
test.beforeEach(async () => { mock = await startMock(); });
test.afterEach(async () => { await mock.stop(); });

type Json = Record<string, any>; // eslint-disable-line @typescript-eslint/no-explicit-any
const page$ = (path: string): Json => structuredClone(mock.pages.get(path)) as Json;

const task = (id: number, status: string, text: string): Json => ({
  id, label: `inbox #${id}`, status, status_text: text, what: `Task ${id}`, repo: "homelab", source: "inbox",
  created: "2026-11-27T08:00:00Z", ended: null, pr_url: null, pr_number: null,
});

/** Make the page tall, scroll down, and mark a row, so a redraw of that row (or a replaced page) shows. */
async function scrollAndMark(page: Page, rowText: string): Promise<number> {
  await page.evaluate((text) => {
    const tall = document.createElement("div");
    tall.style.height = "2500px";
    tall.id = "spacer";
    document.querySelector("main")?.append(tall);
    const row = [...document.querySelectorAll(".row")].find((r) => r.textContent?.includes(text));
    row?.setAttribute("data-marker", "kept");
    window.scrollTo(0, 400);
  }, rowText);
  return page.evaluate(() => window.scrollY);
}

const marked = (page: Page, text: string) => page.locator(".row[data-marker=kept]", { hasText: text });

test.describe("tasks page", () => {
  test("a task status change shows within 2 s", async ({ page }) => {
    await page.goto(`${mock.url}/taken`);
    await expect(page.locator(".row", { hasText: "Update the docs" }).locator(".st")).toHaveText("queued");
    const d = page$("/api/tasks");
    d.queue = [d.queue[0], { ...d.queue[1], status: "running", status_text: "running now" }];
    mock.setPage("/api/tasks", d);
    await expect(page.locator(".row", { hasText: "Update the docs" }).locator(".st")).toHaveText("running now", { timeout: 2000 });
  });

  test("an update keeps scroll position, typed input and unchanged rows", async ({ page }) => {
    await page.goto(`${mock.url}/taken`);
    await page.locator("#text").fill("half a task, not sent yet");
    await page.locator("#text").focus();
    await expect(page.locator(".row", { hasText: "Fix the overview width" })).toBeVisible();
    const y = await scrollAndMark(page, "Fix the overview width");
    expect(y).toBeGreaterThan(0);
    const d = page$("/api/tasks");
    d.queue = [task(280, "queued", "queued"), ...d.queue];
    mock.setPage("/api/tasks", d);
    await expect(page.locator(".row", { hasText: "Task 280" })).toBeVisible({ timeout: 2000 });
    await expect(page.locator("#text")).toHaveValue("half a task, not sent yet");
    await expect(page.locator("#text")).toBeFocused();
    expect(await page.evaluate(() => window.scrollY)).toBe(y);
    await expect(marked(page, "Fix the overview width")).toHaveCount(1); // not redrawn
  });

  test("after a reconnect it shows what changed while disconnected", async ({ page }) => {
    await page.goto(`${mock.url}/taken`);
    await expect(page.locator(".row", { hasText: "Update the docs" })).toBeVisible();
    mock.dropConnections();
    const d = page$("/api/tasks");
    d.queue = [task(290, "running", "running while away")];
    mock.setPage("/api/tasks", d);
    await expect(page.locator(".row", { hasText: "running while away" })).toBeVisible({ timeout: 5000 });
    await expect(page.locator(".row", { hasText: "Update the docs" })).toHaveCount(0);
    expect(mock.open).toBe(1);
  });
});

test.describe("jobs page", () => {
  const draft = (id: number, request: string, status = "ready"): Json => ({ id, status, request });

  test("a finished job draft shows within 2 s", async ({ page }) => {
    await page.goto(`${mock.url}/jobs`);
    await expect(page.locator("h2", { hasText: "Drafts" })).toBeVisible();
    await expect(page.getByText("draft #8")).toHaveCount(0);
    const d = page$("/api/jobs-page");
    d.drafts = [...d.drafts, draft(8, "Every Friday, list open PRs")];
    mock.setPage("/api/jobs-page", d);
    await expect(page.getByText("draft #8")).toBeVisible({ timeout: 2000 });
    await expect(page.getByText("Every Friday, list open PRs")).toBeVisible();
  });

  test("an update keeps scroll position, typed input and unchanged rows", async ({ page }) => {
    await page.goto(`${mock.url}/jobs`);
    await page.locator("#jobtext").fill("a half-typed job");
    await page.locator("#jobtext").focus();
    await expect(page.locator(".row", { hasText: "morning-news" }).first()).toBeVisible();
    const y = await scrollAndMark(page, "inbox-digest");
    expect(y).toBeGreaterThan(0);
    const d = page$("/api/jobs-page");
    d.drafts = [...d.drafts, draft(9, "A new draft")];
    d.claude_runs_today = 3;
    mock.setPage("/api/jobs-page", d);
    await expect(page.getByText("draft #9")).toBeVisible({ timeout: 2000 });
    await expect(page.getByText("Claude runs by jobs today: 3 of 5")).toBeVisible();
    await expect(page.locator("#jobtext")).toHaveValue("a half-typed job");
    await expect(page.locator("#jobtext")).toBeFocused();
    expect(await page.evaluate(() => window.scrollY)).toBe(y);
    await expect(marked(page, "inbox-digest")).toHaveCount(1);
  });

  test("the drafts heading goes away with the last draft", async ({ page }) => {
    await page.goto(`${mock.url}/jobs`);
    await expect(page.locator("h2", { hasText: "Drafts" })).toBeVisible();
    const d = page$("/api/jobs-page");
    d.drafts = [];
    mock.setPage("/api/jobs-page", d);
    await expect(page.locator("h2", { hasText: "Drafts" })).toBeHidden({ timeout: 2000 });
  });

  test("after a reconnect it shows what changed while disconnected", async ({ page }) => {
    await page.goto(`${mock.url}/jobs`);
    await expect(page.getByText("draft #7")).toBeVisible();
    mock.dropConnections();
    const d = page$("/api/jobs-page");
    d.drafts = [draft(7, "Every Monday, summarise the week"), draft(10, "drafted while away")];
    mock.setPage("/api/jobs-page", d);
    await expect(page.getByText("draft #10")).toBeVisible({ timeout: 5000 });
  });
});

test.describe("briefs page", () => {
  const status = (d: Json, text: string): Json => d.drafts.find((b: Json) => b.title === text);

  test("a brief status change shows within 2 s", async ({ page }) => {
    await page.goto(`${mock.url}/briefs`);
    const row = page.locator(".row", { hasText: "A draft brief" });
    await expect(row.locator(".st")).toHaveText("draft");
    const d = page$("/api/briefs");
    const moved = { ...(status(d, "A draft brief") as Json), status: "approved", actions: ["build"] };
    d.drafts = [];
    d.approved = [moved, ...d.approved];
    mock.setPage("/api/briefs", d);
    await expect(page.locator(".row", { hasText: "A draft brief" }).locator(".st")).toHaveText("approved", { timeout: 2000 });
    await expect(page.getByText("No drafts.")).toBeVisible();
  });

  test("a build change shows within 2 s", async ({ page }) => {
    await page.goto(`${mock.url}/briefs`);
    await expect(page.locator(".row", { hasText: "Build H-029" }).locator(".st")).toHaveText("running");
    const d = page$("/api/briefs");
    d.builds = [{ ...d.builds[0], status: "done", status_label: "finished", ended: "2026-11-27T09:00:00Z" }];
    mock.setPage("/api/briefs", d);
    await expect(page.locator(".row", { hasText: "Build H-029" }).locator(".st")).toHaveText("finished", { timeout: 2000 });
  });

  test("an update keeps scroll position, the error shown and unchanged rows", async ({ page }) => {
    await page.goto(`${mock.url}/briefs`);
    await expect(page.locator(".row", { hasText: "Another approved brief" })).toBeVisible();
    // A button's own error stays: an update with the same server error must not wipe it.
    await page.evaluate(() => { const e = document.querySelector<HTMLElement>(".error"); if (e) { e.textContent = "Build failed: HTTP 400"; e.hidden = false; } });
    const y = await scrollAndMark(page, "Another approved brief");
    expect(y).toBeGreaterThan(0);
    const d = page$("/api/briefs");
    d.builds = [{ ...d.builds[0], status_label: "still running" }];
    mock.setPage("/api/briefs", d);
    await expect(page.locator(".row", { hasText: "Build H-029" }).locator(".st")).toHaveText("still running", { timeout: 2000 });
    await expect(page.locator(".error")).toHaveText("Build failed: HTTP 400");
    expect(await page.evaluate(() => window.scrollY)).toBe(y);
    await expect(marked(page, "Another approved brief")).toHaveCount(1);
  });

  test("after a reconnect it shows what changed while disconnected", async ({ page }) => {
    await page.goto(`${mock.url}/briefs`);
    await expect(page.locator(".row", { hasText: "A draft brief" })).toBeVisible();
    mock.dropConnections();
    const d = page$("/api/briefs");
    d.drafts = [{ ...d.drafts[0], id: "H-040", title: "Drafted while away" }];
    mock.setPage("/api/briefs", d);
    await expect(page.locator(".row", { hasText: "Drafted while away" })).toBeVisible({ timeout: 5000 });
    await expect(page.locator(".row", { hasText: "A draft brief" })).toHaveCount(0);
  });
});
