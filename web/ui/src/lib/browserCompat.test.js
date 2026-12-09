import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { fileURLToPath } from "node:url";
import test from "node:test";

// The build targets es2019, so it ships to browsers that predate AbortSignal.timeout
// (Chrome 103). Calling it inside a try block throws before the request is sent, which left the
// Settings page blank on those browsers. Components must build the signal with AbortController
// and clear their own timer instead.
const srcDir = fileURLToPath(new URL("..", import.meta.url));

function componentSources() {
  return readdirSync(srcDir, { recursive: true })
    .filter((name) => name.endsWith(".svelte"))
    .sort()
    .map((path) => ({
      name: path.split(/[\\/]/).join("/"),
      source: readFileSync(`${srcDir}${path}`, "utf8"),
    }));
}

// Blank out comments (keeping newlines) so prose that names the missing API is not a hit.
const COMMENT_PATTERNS = [
  /(?:<!--[\s\S]*?-->|\{\/\*[\s\S]*?\*\/\}|\/\*[\s\S]*?\*\/)/g,
  /(^|[;{},)])([ \t]*)\/\/[^\n]*/gm,
];

function maskComments(source) {
  return COMMENT_PATTERNS.reduce(
    (text, pattern) => text.replace(pattern, (match) => match.replace(/[^\n]/g, " ")),
    source,
  );
}

function usesOneShotTimeout(source) {
  return /AbortSignal\s*\.\s*timeout/.test(maskComments(source));
}

test("no component relies on AbortSignal.timeout", () => {
  const offenders = componentSources()
    .filter(({ source }) => usesOneShotTimeout(source))
    .map(({ name }) => name);
  assert.deepEqual(offenders, []);
});

test("the scan ignores a comment that only names the old API", () => {
  assert.equal(usesOneShotTimeout("const a = 1; // AbortSignal.timeout is unavailable"), false);
  assert.equal(usesOneShotTimeout("{/* AbortSignal.timeout is unavailable */}"), false);
  assert.equal(usesOneShotTimeout("const s = AbortSignal.timeout(1)"), true);
});

test("Settings bounds /api/status with an AbortController it clears", () => {
  const settings = readFileSync(`${srcDir}views/Settings.svelte`, "utf8");
  assert.match(settings, /new AbortController\(\)/);
  assert.match(settings, /clearTimeout\(timer\)/);
});
