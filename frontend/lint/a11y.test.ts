import { execFileSync } from "node:child_process";
import { expect, test } from "vitest";

interface Report { diagnostics: { code: string; labels: { span: { line: number } }[] }[] }

/** What the real linter, with the real configuration, says of a fixture: `line rule`. */
function lint(name: string): string[] {
  let out: string;
  try {
    out = execFileSync("npx", ["oxlint", "-c", ".oxlintrc.json", "--no-ignore", "--format=json", `lint/fixtures/${name}`], { encoding: "utf8" });
  } catch (e) {
    out = (e as { stdout: string }).stdout; // findings make it exit with 1
  }
  return (JSON.parse(out) as Report).diagnostics
    .map((d) => `${d.labels[0]?.span.line} ${d.code.replace(/^.*\((.*)\)$/, "$1")}`).sort();
}

test("unlabelled fields, nameless buttons, wrong aria and unused code are refused", () => {
  expect(lint("bad.ts")).toEqual([
    "10 valid-aria", "11 valid-aria", "12 valid-aria", "3 no-unused-vars",
    "5 control-label", "6 control-label", "7 element-name", "8 element-name", "9 element-name"]);
});

test("labelled fields and named buttons pass", () => {
  expect(lint("good.ts")).toEqual([]);
});
