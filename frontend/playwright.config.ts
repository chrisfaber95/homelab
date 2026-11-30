import { defineConfig } from "@playwright/test";

const port = Number(process.env.E2E_PORT ?? 4173);

// Presence checks of the homelab page (H-029). `npm run build` first: the server serves dist/.
// On the box the full Chromium does not start (no libcairo); point PLAYWRIGHT_CHROMIUM_PATH at a chrome-headless-shell.
export default defineConfig({
  testDir: "e2e",
  fullyParallel: true,
  forbidOnly: !!process.env.CI,
  reporter: process.env.CI ? [["list"], ["html", { open: "never" }]] : "list",
  use: {
    baseURL: `http://127.0.0.1:${port}`,
    locale: "nl-NL",
    timezoneId: "Europe/Amsterdam",
    colorScheme: "dark",
    launchOptions: process.env.PLAYWRIGHT_CHROMIUM_PATH ? { executablePath: process.env.PLAYWRIGHT_CHROMIUM_PATH } : {},
  },
  webServer: { command: "node e2e/serve.mjs", url: `http://127.0.0.1:${port}/`, reuseExistingServer: !process.env.CI },
});
