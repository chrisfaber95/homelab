// Push behaviour of the task log and the overview (H-031), against the stream-holding mock server (mock-server.ts): live
// lines and state, final state, catching up, resume without gaps, backoff, restart, dead connections, one stream per
// tab and hidden tabs. Real time where a test measures a reaction (1 s and 2 s), the page's fake clock where it measures
// a delay of the client (backoff, dead connection).
import { expect, test, type Page } from "@playwright/test";
import { HOME_STATE } from "./fixtures";
import { liveItem, MEASURE_AFTER, startMock, type MockServer } from "./mock-server";

let mock: MockServer;
test.beforeEach(async () => { mock = await startMock(); });
test.afterEach(async () => { await mock.stop(); });

const log = (page: Page) => page.locator(".log").first();
const rows = (page: Page) => page.locator(".log > div:not(.log-end)");
const live = (page: Page) => page.locator(".live-item");

/** Lets a test hide and show the tab: `document.hidden` is read-only in a headless page. */
async function hideable(page: Page): Promise<(hidden: boolean) => Promise<void>> {
  await page.addInitScript(() => {
    let hidden = false;
    Object.defineProperty(document, "hidden", { get: () => hidden });
    Object.defineProperty(document, "visibilityState", { get: () => (hidden ? "hidden" : "visible") });
    (window as unknown as { setHidden: (h: boolean) => void }).setHidden = (h) => {
      hidden = h;
      document.dispatchEvent(new Event("visibilitychange"));
    };
  });
  return (h) => page.evaluate((x) => (window as unknown as { setHidden: (h: boolean) => void }).setHidden(x), h);
}

/** The page's clock stands still until the test moves it, so a delay is measured exactly. */
async function frozenClock(page: Page): Promise<void> {
  const start = new Date("2026-12-01T10:00:00Z");
  await page.clock.install({ time: start });
  await page.clock.pauseAt(new Date(start.getTime() + 1000));
}

const overviewWith = (...whats: string[]) => ({
  items: whats.map((w, i) => liveItem(300 + i, w)), queued: 0, activity: "busy",
});

test.describe("task log", () => {
  test("a new log line shows within 1 s", async ({ page }) => {
    await page.goto(`${mock.url}/task/270`);
    await expect(log(page)).toContainText("No lines yet.");
    mock.appendLog("t270", "first line");
    await expect(log(page)).toContainText("first line", { timeout: 1000 });
    mock.appendLog("t270", "second line");
    await expect(log(page)).toContainText("second line", { timeout: 1000 });
    await expect(log(page)).not.toContainText("No lines yet.");
  });

  test("the first connect shows the lines written before the page opened", async ({ page }) => {
    for (const t of ["a", "b", "c"]) mock.appendLog("t270", t);
    await page.goto(`${mock.url}/task/270`);
    await expect(rows(page)).toHaveCount(3);
  });

  test("a finished task shows its final state without a reload", async ({ page }) => {
    await page.goto(`${mock.url}/task/270`);
    await expect(page.locator(".st").first()).toHaveText("running");
    mock.appendLog("t270", "last line");
    mock.finish("t270");
    await expect(page.locator(".st").first()).toHaveText("done", { timeout: 2000 });
    await expect(log(page)).toContainText("last line");
    await expect(log(page)).toContainText("Done.");
    // The stream is closed and not reopened.
    await page.waitForTimeout(300);
    const attempts = mock.attempts;
    await page.waitForTimeout(1500);
    expect(mock.attempts).toBe(attempts);
    expect(mock.open).toBe(0);
  });

  test("after a reconnect every line shows exactly once", async ({ page }) => {
    for (let i = 0; i < 5; i++) mock.appendLog("t270", `line ${i}`);
    await page.goto(`${mock.url}/task/270`);
    await expect(rows(page)).toHaveCount(5);
    mock.dropConnections();
    for (let i = 5; i < 10; i++) mock.appendLog("t270", `line ${i}`); // written while disconnected
    await expect(rows(page)).toHaveCount(10, { timeout: 5000 });
    mock.appendLog("t270", "line 10");
    await expect(rows(page)).toHaveCount(11);
    await page.waitForTimeout(300);
    const texts = await rows(page).allTextContents();
    expect(texts.map((t) => t.replace(/^\d\d:\d\d:\d\d/, ""))).toEqual(Array.from({ length: 11 }, (_, i) => `line ${i}`));
  });
});

test.describe("overview live list", () => {
  test("shows the current state on the first connect", async ({ page }) => {
    mock.setLive(overviewWith("changed before the page opened"));
    await page.goto(`${mock.url}/`);
    await expect(live(page)).toContainText("changed before the page opened");
  });

  test("a new or changed item shows within 2 s", async ({ page }) => {
    await page.goto(`${mock.url}/`);
    await expect(live(page)).toHaveCount(1);
    mock.setLive(overviewWith("one", "two"));
    await expect(live(page)).toHaveCount(2, { timeout: 2000 });
    mock.setLive(overviewWith("one", "two renamed"));
    await expect(live(page).nth(1)).toContainText("two renamed", { timeout: 2000 });
    mock.setLive({ items: [], queued: 0, activity: "Nothing running." });
    await expect(page.locator(".empty")).toBeVisible({ timeout: 2000 });
  });

  test("a usage limit that is reached meanwhile shows without a reload", async ({ page }) => {
    await page.goto(`${mock.url}/`);
    await expect(page.locator("#usage-limit")).toContainText("is not reached");
    mock.setLive({ ...overviewWith("one"), usage_limit: { state: "reached", reached: true, resets_at: null } });
    await expect(page.locator("#usage-limit")).toContainText("is reached. Kitt starts no tasks", { timeout: 2000 });
  });

  test("after a reconnect it shows what changed while disconnected", async ({ page }) => {
    await page.goto(`${mock.url}/`);
    await expect(live(page)).toHaveCount(1);
    mock.dropConnections();
    mock.setLive(overviewWith("while away", "also while away"));
    await expect(live(page)).toHaveCount(2, { timeout: 5000 });
  });
});

test.describe("forge card", () => {
  const status = (page: Page) => page.locator("#forge-status");
  const withForge = (forge: object | null, ...items: ReturnType<typeof liveItem>[]) => ({ items, queued: 0, activity: "busy", forge });
  const running = { ...liveItem(1, "Edit: a.py"), key: "f1", title: "Forge", cancel: null };

  test("follows the overview's stream and never asks for forge itself", async ({ page }) => {
    const asked: string[] = [];
    page.on("request", (r) => { if (new URL(r.url()).pathname.startsWith("/api/forge")) asked.push(r.url()); });
    await page.clock.install();
    mock.setLive(withForge({ running: false }));
    await page.goto(`${mock.url}/`);
    await expect(status(page)).toHaveText("Stopped");
    mock.setLive(withForge({ running: true, step: "build", project: "ashfall" }));
    await expect(status(page)).toHaveText("Running: build (ashfall)", { timeout: 2000 });
    await page.clock.runFor(35_000); // three rounds of the timer the card used to have
    expect(asked).toEqual([]);
  });

  test("says when forge needs Chris, and when it can't be reached", async ({ page }) => {
    mock.setLive(withForge({ running: true, step: "push", fault: "no gitleaks" }));
    await page.goto(`${mock.url}/`);
    await expect(status(page)).toHaveText("Needs you: no gitleaks");
    await expect(status(page)).toHaveClass(/error/);
    mock.setLive(withForge(null));
    await expect(status(page)).toHaveText("Forge is not reachable.", { timeout: 2000 });
    mock.setLive(withForge({ running: false, fault: null }));
    await expect(status(page)).toHaveText("Stopped", { timeout: 2000 });
    await expect(status(page)).not.toHaveClass(/error/);
  });

  test("its log is pushed line by line, and the card is right again when the log is closed", async ({ page }) => {
    mock.setLive(withForge({ running: true, step: "build" }, running));
    mock.appendLog("f1", "started");
    await page.goto(`${mock.url}/`);
    await page.getByRole("button", { name: "Show log" }).click();
    await expect(log(page)).toContainText("started");
    mock.appendLog("f1", "Bash: ls");
    await expect(rows(page)).toHaveCount(2, { timeout: 1000 });
    mock.setLive(withForge({ running: true, step: "review" }, running));
    await page.getByRole("button", { name: "Hide log" }).click();
    await expect(status(page)).toHaveText("Running: review", { timeout: 2000 });
  });
});

test.describe("home card", () => {
  const card = (page: Page) => page.locator("#home");
  const homeWith = (lightsOn: number, name: string) => ({
    ...HOME_STATE, lights_on: lightsOn, items: [{ ...(HOME_STATE.items[0] as object), name, on: lightsOn > 0 }],
  });

  test("shows the state of the first home event, on the tab's one stream", async ({ page }) => {
    await page.goto(`${mock.url}/`);
    await expect(card(page)).toContainText("1 light on");
    await expect(card(page).locator(".home-item")).toContainText("Desk");
    await page.waitForTimeout(MEASURE_AFTER + 200);
    expect(mock.open).toBe(1);
    expect(mock.maxOpen).toBe(1);
  });

  test("a home event shows within 2 s, without a state event", async ({ page }) => {
    await page.goto(`${mock.url}/`);
    await expect(card(page)).toContainText("1 light on");
    mock.setHome(homeWith(0, "Desk lamp"));
    await expect(card(page)).toContainText("0 lights on", { timeout: 2000 });
    await expect(card(page).locator(".home-item")).toContainText("Desk lamp");
  });

  test("shows that home is not allowed when the event carries an error", async ({ page }) => {
    await page.goto(`${mock.url}/`);
    await expect(card(page)).toContainText("1 light on");
    mock.setHome({ error: "unknown client" });
    await expect(card(page)).toContainText("Home is not available: unknown client", { timeout: 2000 });
  });

  test("retries with a growing delay through the shared client, capped at 30 s", async ({ page }) => {
    mock.refuse = true;
    await frozenClock(page);
    await page.goto(`${mock.url}/`);
    const settle = (): Promise<void> => page.waitForTimeout(150);
    await expect.poll(() => mock.attempts).toBe(1);
    const attemptAt: number[] = [];
    let at = 0;
    for (const [i, delay] of [1000, 2000, 4000, 8000, 16000, 30000, 30000].entries()) {
      await settle();
      await page.clock.runFor(delay);
      await expect.poll(() => mock.attempts).toBe(i + 2);
      at += delay;
      attemptAt.push(at);
    }
    expect(attemptAt).toEqual([1000, 3000, 7000, 15000, 31000, 61000, 91000]);
    expect(mock.maxOpen).toBe(0); // never more than the one (refused) stream at a time
  });

  test("is live again within 35 s after the backend restarts", async ({ page }) => {
    test.setTimeout(60_000);
    await page.goto(`${mock.url}/`);
    await expect(card(page)).toContainText("1 light on");
    await mock.stop();
    await page.waitForTimeout(3000);
    mock.home = homeWith(3, "Desk");
    await mock.start();
    await expect(card(page)).toContainText("3 lights on", { timeout: 35_000 });
    expect(mock.open).toBe(1);
  });
});

test.describe("connection handling", () => {
  test("retries with a growing delay, capped at 30 s", async ({ page }) => {
    mock.refuse = true;
    await frozenClock(page);
    await page.goto(`${mock.url}/`);
    const settle = (): Promise<void> => page.waitForTimeout(150); // real time: let the refused fetch finish and the retry get scheduled
    await expect.poll(() => mock.attempts).toBe(1);
    const delays = [1000, 2000, 4000, 8000, 16000, 30000, 30000];
    for (const [i, delay] of delays.entries()) {
      await settle();
      await page.clock.runFor(delay - 1); // one millisecond early: no attempt yet
      await settle();
      expect(mock.attempts, `no attempt before ${delay} ms`).toBe(i + 1);
      await page.clock.runFor(1);
      await expect.poll(() => mock.attempts, `an attempt after ${delay} ms`).toBe(i + 2);
    }
  });

  test("is live again within 35 s after the backend restarts", async ({ page }) => {
    test.setTimeout(60_000);
    await page.goto(`${mock.url}/`);
    await expect(live(page)).toHaveCount(1);
    await mock.stop();
    await page.waitForTimeout(3000);
    mock.setLive(overviewWith("after the restart", "second"));
    await mock.start();
    await expect(live(page)).toHaveCount(2, { timeout: 35_000 });
    expect(mock.open).toBe(1);
  });

  test("replaces a connection that went silently dead", async ({ page }) => {
    await frozenClock(page);
    await page.goto(`${mock.url}/`);
    await expect(live(page)).toHaveCount(1);
    mock.silenceOpenStreams();
    mock.setLive(overviewWith("seen on the new connection")); // the silent connection does not get this
    await page.waitForTimeout(200);
    await expect(live(page)).toHaveCount(1);
    expect(mock.attempts).toBe(1);
    await page.clock.runFor(24_000); // inside the 25 s of silence the client allows
    await page.waitForTimeout(200);
    expect(mock.attempts).toBe(1);
    await page.clock.runFor(2_000); // past it: dead, replaced after the first retry delay
    await page.clock.runFor(1_000);
    await expect(live(page)).toContainText("seen on the new connection");
    expect(mock.attempts).toBe(2);
  });

  test("a keep-alive comment keeps a quiet connection", async ({ page }) => {
    mock.keepAliveMs = 100;
    await mock.stop();
    await mock.start();
    await frozenClock(page);
    await page.goto(`${mock.url}/`);
    await expect(live(page)).toHaveCount(1);
    for (let i = 0; i < 4; i++) { await page.waitForTimeout(300); await page.clock.runFor(10_000); } // 40 s of fake time
    expect(mock.attempts).toBe(1);
  });

  test("a tab holds one stream, also with a log open on the overview", async ({ page }) => {
    mock.appendLog("t274", "a log line");
    await page.goto(`${mock.url}/`);
    await expect(live(page)).toHaveCount(1);
    expect(mock.open).toBe(1);
    await page.getByRole("button", { name: "Show log" }).click();
    await expect(log(page)).toContainText("a log line");
    await page.waitForTimeout(300);
    expect(mock.open).toBe(1);
    await page.getByRole("button", { name: "Hide log" }).click();
    await page.waitForTimeout(MEASURE_AFTER + 200);
    expect(mock.open).toBe(1);
    expect(mock.maxOpen).toBe(1);
  });

  test("a hidden tab closes its stream and shows the current state when visible again", async ({ page }) => {
    const setHidden = await hideable(page);
    await page.goto(`${mock.url}/`);
    await expect(live(page)).toHaveCount(1);
    await setHidden(true);
    await expect.poll(() => mock.open).toBe(0);
    mock.setLive(overviewWith("one", "two", "three"));
    await page.waitForTimeout(500);
    await expect(live(page)).toHaveCount(1); // nothing arrives while hidden
    await setHidden(false);
    await expect(live(page)).toHaveCount(3, { timeout: 2000 });
    expect(mock.open).toBe(1);
    await page.waitForTimeout(MEASURE_AFTER + 100);
    expect(mock.maxOpen).toBe(1);
  });

  test("a hidden task page resumes its log without a gap or a duplicate", async ({ page }) => {
    const setHidden = await hideable(page);
    mock.appendLog("t270", "line 0");
    await page.goto(`${mock.url}/task/270`);
    await expect(rows(page)).toHaveCount(1);
    await setHidden(true);
    await expect.poll(() => mock.open).toBe(0);
    mock.appendLog("t270", "line 1");
    mock.appendLog("t270", "line 2");
    await setHidden(false);
    await expect(rows(page)).toHaveCount(3, { timeout: 2000 });
    await page.waitForTimeout(300);
    expect(await rows(page).count()).toBe(3);
  });
});
