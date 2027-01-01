// The job, draft, run and research pages update in place (HL-12), against the stream-holding mock server: no reload, and
// typed text, focus and scroll survive an update.
import { expect, test, type Locator, type Page } from "@playwright/test";
import type { components } from "../src/api/schema";
import { MEASURE_AFTER, startMock, type MockServer } from "./mock-server";

type Schemas = components["schemas"];

let mock: MockServer;
test.beforeEach(async () => { mock = await startMock(); });
test.afterEach(async () => { await mock.stop(); });

const facts: Schemas["JobFacts"] = {
  when: "every day at 7:00", schedule: "0 7 * * *", timezone: "Europe/Amsterdam", paused: false, next_times: ["Sat 2 Jan 07:00"],
  kind: "prompt", model: "local", mode: null, repo: null, script: null, sources: [], deliver: "page", nothing: null, skills: [],
  minutes: null, instruction: "Tell me what went wrong overnight.",
};
const run = (id: number, status: string): Schemas["JobRunSummary"] => ({
  id, job: "night", job_url: "/job/night", url: `/run/${id}`, due: `run ${id}`, status, status_label: status, model: "local",
  manual: false, pr: null, summary: "",
} as Schemas["JobRunSummary"]);
// A long history, so that the page scrolls.
const history = (newest: string) => [run(40, newest), ...Array.from({ length: 30 }, (_, i) => run(39 - i, "done"))];
const job = (over: Partial<Schemas["JobDetail"]> = {}): Schemas["JobDetail"] => ({
  name: "night", text: "file, version 1", error: null, paused: false, facts, runs: history("queued"), refresh: true, ...over });
const draft = (over: Partial<Schemas["DraftDetail"]> = {}): Schemas["DraftDetail"] => ({
  id: 5, base: null, request: "Every night", status: "drafting", error: null, text: "", text_error: null, facts: null, refresh: true, ...over,
} as Schemas["DraftDetail"]);
const runDetail = (over: Partial<Schemas["RunDetail"]> = {}): Schemas["RunDetail"] => ({
  id: 40, job: "night", job_url: "/job/night", due: "run 40", status: "queued", status_label: "queued", model: "local", text: "",
  note: null, cancellable: true, log_key: "r40", refresh: true, ...over,
} as Schemas["RunDetail"]);
const research = (over: Partial<Schemas["ResearchPage"]> = {}): Schemas["ResearchPage"] => ({
  modes: ["quick", "deep"], claude_runs_today: 1, claude_cap: 20, runs: history("queued"), refresh: true, ...over });

/** Opens a page and marks its document; the returned check fails after a reload. */
async function open(page: Page, path: string): Promise<() => Promise<void>> {
  await page.goto(`${mock.url}${path}`);
  await expect(page.locator("main h1")).toBeVisible();
  await page.evaluate(() => { (window as unknown as { sameDocument: boolean }).sameDocument = true; });
  return async () => expect(await page.evaluate(() => (window as unknown as { sameDocument?: boolean }).sameDocument)).toBe(true);
}

/** Types in a field, makes an update, and checks that the text, the focus and the scroll position are as they were. */
async function typingSurvives(page: Page, field: Locator, update: () => Promise<void>): Promise<void> {
  await field.fill("half a sente");
  const scroll = await page.evaluate(() => window.scrollY);
  await update();
  await expect(field).toHaveValue("half a sente");
  await expect(field).toBeFocused();
  expect(await page.evaluate(() => window.scrollY)).toBe(scroll);
  await page.keyboard.type("nce");
  await expect(field).toHaveValue("half a sentence");
}

const newest = (page: Page) => page.locator(".row .st").first();

test("job: a run that ends and a pause show without a reload", async ({ page }) => {
  mock.setPage("/api/job/night", job());
  const same = await open(page, "/job/night");
  await expect(newest(page)).toHaveText("queued");
  mock.setPage("/api/job/night", job({ runs: history("done"), paused: true, facts: { ...facts, paused: true } }));
  await expect(newest(page)).toHaveText("done", { timeout: 2000 });
  await expect(page.getByRole("button", { name: "Resume" })).toBeVisible();
  await expect(page.getByRole("button", { name: "Pause" })).toHaveCount(0);
  await same();
});

test("job: text typed in both fields survives an update", async ({ page }) => {
  mock.setPage("/api/job/night", job());
  await open(page, "/job/night");
  await typingSurvives(page, page.getByLabel("What to change"), async () => {
    mock.setPage("/api/job/night", job({ runs: history("running"), facts: { ...facts, when: "every day at 8:00" } }));
    await expect(newest(page)).toHaveText("running");
  });
  await typingSurvives(page, page.getByLabel("Job file"), async () => {
    mock.setPage("/api/job/night", job({ runs: history("done"), paused: true }));
    await expect(newest(page)).toHaveText("done");
  });
  await expect(page.getByLabel("What to change")).toHaveValue("half a sentence");
});

test("job: a changed file shows, unless it is being edited: then the page says so", async ({ page }) => {
  mock.setPage("/api/job/night", job());
  await open(page, "/job/night");
  const file = page.getByLabel("Job file");
  await expect(file).toHaveValue("file, version 1");
  mock.setPage("/api/job/night", job({ text: "file,\r\nversion 2" }));
  await expect(file).toHaveValue("file,\nversion 2");
  mock.setPage("/api/job/night", job({ text: "file, version 3" })); // line ends are not typing
  await expect(file).toHaveValue("file, version 3");
  await file.fill("my version");
  mock.setPage("/api/job/night", job({ text: "file, version 4" }));
  await expect(page.getByRole("status").filter({ hasText: "changed while you were typing" })).toBeVisible();
  await expect(file).toHaveValue("my version");
});

test("job: a deleted job says so and its stream is not reopened", async ({ page }) => {
  mock.setPage("/api/job/night", job());
  const same = await open(page, "/job/night");
  await expect.poll(() => mock.open).toBe(1);
  mock.deletePage("/api/job/night");
  await expect(page.locator("main")).toContainText("This job was deleted.");
  const attempts = mock.attempts;
  await page.waitForTimeout(1500);
  expect(mock.attempts).toBe(attempts);
  await same();
});

test("draft: the finished draft shows without a reload, and its edited file survives an update", async ({ page }) => {
  mock.setPage("/api/draft/5", draft());
  const same = await open(page, "/draft/5");
  await expect(page.locator("main")).toContainText("Claude is drafting the job");
  mock.setPage("/api/draft/5", draft({ status: "ready", facts, text: "the draft", refresh: false }));
  const file = page.getByLabel("Job file");
  await expect(file).toHaveValue("the draft", { timeout: 2000 });
  await expect(page.locator("main")).not.toContainText("Claude is drafting the job");
  await typingSurvives(page, file, async () => {
    mock.setPage("/api/draft/5", draft({ status: "ready", facts: { ...facts, when: "at noon" }, text: "the draft", text_error: "no such skill", refresh: false }));
    await expect(page.locator("main")).toContainText("no such skill");
  });
  mock.setPage("/api/draft/5", draft({ status: "confirmed", facts, text: "the draft", refresh: false }));
  await expect(page.locator("main")).toContainText("Confirmed.");
  await same();
});

test("run: queued, running with its log, and done, without a reload and over one stream at a time", async ({ page }) => {
  mock.setPage("/api/run/40", runDetail());
  const same = await open(page, "/run/40");
  const status = page.locator(".row-title .st");
  await expect(status).toHaveText("queued");
  mock.setPage("/api/run/40", runDetail({ status: "running", status_label: "running", refresh: false }));
  await expect(status).toHaveText("running", { timeout: 2000 });
  mock.appendLog("r40", "first line");
  await expect(page.locator(".log")).toContainText("first line");
  mock.setPage("/api/run/40", runDetail({ status: "done", status_label: "done", text: "All quiet.", cancellable: false, refresh: false }));
  mock.finish("r40");
  await expect(status).toHaveText("done", { timeout: 2000 });
  await expect(page.locator("main pre")).toHaveText("All quiet.");
  await expect(page.getByRole("button", { name: "Cancel" })).toHaveCount(0);
  await expect(page.locator(".log")).toContainText("first line"); // the log stays as it was, also when the state stream is back
  await page.waitForTimeout(MEASURE_AFTER + 100);
  await expect(page.locator(".log > div:not(.log-end)")).toHaveCount(1);
  expect(mock.maxOpen).toBe(1);
  await same();
});

test("research: a finished report shows without a reload, and a typed question survives", async ({ page }) => {
  mock.setPage("/api/research", research());
  const same = await open(page, "/research");
  await typingSurvives(page, page.getByLabel("Question"), async () => {
    mock.setPage("/api/research", research({ runs: history("done"), claude_runs_today: 2 }));
    await expect(newest(page)).toHaveText("done", { timeout: 2000 });
  });
  await expect(page.locator("main")).toContainText("2 of 20 today");
  await same();
});
