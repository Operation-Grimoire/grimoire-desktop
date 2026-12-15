import assert from "node:assert/strict";
import { test } from "node:test";
import {
  ONBOARDING_STEPS,
  clampOnboardingIndex,
  isLastOnboardingStep,
  nextOnboardingMove,
  onboardingLanguages,
  previousOnboardingIndex,
  toggleOnboardingLanguage,
} from "../src/utils/onboarding.ts";

test("onboarding runs welcome, languages, then appearance", () => {
  assert.deepEqual([...ONBOARDING_STEPS], ["welcome", "languages", "appearance"]);
  assert.deepEqual(nextOnboardingMove(0), { kind: "step", index: 1 });
  assert.deepEqual(nextOnboardingMove(1), { kind: "step", index: 2 });
  assert.deepEqual(nextOnboardingMove(2), { kind: "finish" });
  assert.equal(isLastOnboardingStep(2), true);
  assert.equal(isLastOnboardingStep(0), false);
});

test("Back stops at the first step and out-of-range indexes are clamped", () => {
  assert.equal(previousOnboardingIndex(2), 1);
  assert.equal(previousOnboardingIndex(0), 0);
  assert.equal(clampOnboardingIndex(-4), 0);
  assert.equal(clampOnboardingIndex(99), 2);
  assert.equal(clampOnboardingIndex(Number.NaN), 0);
  assert.deepEqual(nextOnboardingMove(99), { kind: "finish" });
});

test("offered languages merge extensions, common ones and saved picks", () => {
  const offered = onboardingLanguages(["EN", "multi", "tl", ""], ["xx", "fil"]);
  assert.ok(offered.includes("en"));
  assert.ok(offered.includes("tl"));
  assert.ok(offered.includes("fil"));
  assert.ok(offered.includes("ja"));
  assert.ok(!offered.includes("multi"));
  assert.ok(!offered.includes("xx"));
  assert.deepEqual(offered, [...offered].sort());
  assert.equal(new Set(offered).size, offered.length);
});

test("toggling languages keeps a sorted explicit selection; empty means all", () => {
  assert.deepEqual(toggleOnboardingLanguage([], "JA"), ["ja"]);
  assert.deepEqual(toggleOnboardingLanguage(["ja"], "en"), ["en", "ja"]);
  assert.deepEqual(toggleOnboardingLanguage(["en", "ja"], "ja"), ["en"]);
  assert.deepEqual(toggleOnboardingLanguage(["en"], "en"), []);
});
