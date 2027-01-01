import { expect, test } from "vitest";
import { limitText } from "./own";

test("an unknown usage limit never reads as not reached", () => {
  const text = limitText({ state: "unknown", resets_at: null });
  expect(text).toContain("not known");
  expect(text).not.toContain("not reached");
});

test("a reached limit names its reset time only when Claude gave one", () => {
  const at = "2026-12-31T13:10:00Z";
  expect(limitText({ state: "reached", resets_at: at })).toContain(`resets at ${new Date(at).toLocaleString()}`);
  expect(limitText({ state: "reached", resets_at: null })).toContain("is reached. Kitt");
});
