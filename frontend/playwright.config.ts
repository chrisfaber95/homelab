import { defineConfig } from "@playwright/test";

const port = Number(process.env.E2E_PORT ?? 4173);

// Visual baseline of the homelab page (H-029). `npm run build` first: the server serves dist/.
// On the box the full Chromium does not start (no libcairo); point PLAYWRIGHT_CHROMIUM_PATH at a chrome-headless-shell.
export default defineConfig({
  testDir: "e2e",
  // One baseline per page and width, not per browser or platform: CI (ubuntu-24.04) and the box are both Linux.
  snapshotPathTemplate: "{testDir}/baselines/{arg}{ext}",
  fullyParallel: true,
  forbidOnly: !!process.env.CI,
  reporter: process.env.CI ? [["list"], ["html", { open: "never" }]] : "list",
  expect: {
    // Text antialiasing differs a little between machines; a real style change moves far more pixels than this.
    toHaveScreenshot: { maxDiffPixelRatio: 0.002, threshold: 0.2, animations: "disabled", caret: "hide" },
  },
  use: {
    baseURL: `http://127.0.0.1:${port}`,
    locale: "nl-NL",
    timezoneId: "Europe/Amsterdam",
    colorScheme: "dark",
    launchOptions: process.env.PLAYWRIGHT_CHROMIUM_PATH ? { executablePath: process.env.PLAYWRIGHT_CHROMIUM_PATH } : {},
  },
  webServer: { command: "node e2e/serve.mjs", url: `http://127.0.0.1:${port}/`, reuseExistingServer: !process.env.CI },
});
