import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import {
  normalizeProgressFraction,
  progressFractionForScroll,
  scrollTopForFraction,
} from "../src/utils/readerProgress.ts";

test("normalizeProgressFraction clamps valid numbers and rejects non-finite or missing inputs", () => {
  assert.equal(normalizeProgressFraction(0), 0);
  assert.equal(normalizeProgressFraction(-0), 0);
  assert.equal(normalizeProgressFraction(-0.25), 0);
  assert.equal(normalizeProgressFraction(0.64), 0.64);
  assert.equal(normalizeProgressFraction(1), 1);
  assert.equal(normalizeProgressFraction(1.42), 1);
  assert.equal(normalizeProgressFraction(Number.NaN), null);
  assert.equal(normalizeProgressFraction(Number.POSITIVE_INFINITY), null);
  assert.equal(normalizeProgressFraction(Number.NEGATIVE_INFINITY), null);
  assert.equal(normalizeProgressFraction(null), null);
  assert.equal(normalizeProgressFraction(undefined), null);
});

test("progressFractionForScroll handles empty/short chapters, overscroll, top, bottom and normal scrolling", () => {
  // Empty or non-scrollable chapter
  assert.equal(progressFractionForScroll(0, 0, 800), 0);
  assert.equal(progressFractionForScroll(0, 500, 800), 0);
  assert.equal(progressFractionForScroll(10, 800, 800), 0);

  // Top, rubber-band negative overscroll, mid, bottom, positive overscroll
  assert.equal(progressFractionForScroll(0, 2800, 800), 0);
  assert.equal(progressFractionForScroll(-40, 2800, 800), 0);
  assert.equal(progressFractionForScroll(1000, 2800, 800), 0.5);
  assert.equal(progressFractionForScroll(1280, 2800, 800), 0.64);
  assert.equal(progressFractionForScroll(2000, 2800, 800), 1);
  assert.equal(progressFractionForScroll(2050, 2800, 800), 1);

  // Non-finite inputs never produce NaN
  assert.equal(progressFractionForScroll(Number.NaN, 2800, 800), 0);
  assert.equal(progressFractionForScroll(500, Number.POSITIVE_INFINITY, 800), 0);
});

test("scrollTopForFraction restores accurately across different screen sizes and viewports", () => {
  // Same synced 64% fraction restores proportionally on narrow phone-like vs wide desktop viewports
  assert.equal(scrollTopForFraction(0.64, 5800, 800), 3200);
  assert.equal(scrollTopForFraction(0.64, 2800, 800), 1280);
  assert.equal(scrollTopForFraction(0.64, 1500, 900), 384);

  // Exact boundaries: top = 0, bottom = maxScroll
  assert.equal(scrollTopForFraction(0, 2800, 800), 0);
  assert.equal(scrollTopForFraction(1, 2800, 800), 2000);

  // Out-of-range clamped safely
  assert.equal(scrollTopForFraction(-0.5, 2800, 800), 0);
  assert.equal(scrollTopForFraction(1.5, 2800, 800), 2000);

  // Empty/non-scrollable chapter stays at 0
  assert.equal(scrollTopForFraction(0.75, 400, 800), 0);
  assert.equal(scrollTopForFraction(1, 0, 800), 0);

  // Non-finite inputs fall back to 0
  assert.equal(scrollTopForFraction(Number.NaN, 2800, 800), 0);
  assert.equal(scrollTopForFraction(Number.POSITIVE_INFINITY, 2800, 800), 0);
});

test("ReaderView restores synced fraction and flushes position/idleSync on blur, visibilitychange and pagehide", () => {
  const source = readFileSync(new URL("../src/views/ReaderView.tsx", import.meta.url), "utf8");
  assert.match(source, /scrollTopForFraction\(vp\.fraction/);
  assert.match(source, /window\.addEventListener\("blur",\s*flushAndPause\)/);
  assert.match(source, /window\.addEventListener\("pagehide",\s*flushAndPause\)/);
  assert.match(source, /document\.addEventListener\("visibilitychange",\s*onVisibilityChange\)/);
});
