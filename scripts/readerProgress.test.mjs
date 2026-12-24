import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import {
  contentFitsViewport,
  normalizeProgressFraction,
  openingMarksRead,
  progressFractionForScroll,
  scrollMarksRead,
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

test("a chapter fits only when all of it is on screen", () => {
  assert.equal(contentFitsViewport(500, 800), true);
  assert.equal(contentFitsViewport(800, 800), true);
  // The two heights are rounded apart.
  assert.equal(contentFitsViewport(801, 800), true);
  assert.equal(contentFitsViewport(802, 800), false);
  assert.equal(contentFitsViewport(5800, 800), false);
  // Nothing laid out, or no measurement, is not a chapter on screen.
  assert.equal(contentFitsViewport(0, 800), false);
  assert.equal(contentFitsViewport(800, 0), false);
  assert.equal(contentFitsViewport(Number.NaN, 800), false);
  assert.equal(contentFitsViewport(500, Number.NaN), false);
});

test("progressFractionForScroll handles empty/short chapters, overscroll, top, bottom and normal scrolling", () => {
  // Nothing laid out
  assert.equal(progressFractionForScroll(0, 0, 800), 0);

  // A chapter that fits on screen is read to its end without scrolling
  assert.equal(progressFractionForScroll(0, 500, 800), 1);
  assert.equal(progressFractionForScroll(0, 800, 800), 1);
  assert.equal(progressFractionForScroll(0, 801, 800), 1);
  assert.equal(progressFractionForScroll(0, 802, 800), 0);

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

/** A chapter of equally tall paragraphs seen through an 800px window. */
function chapterView(count, height, scrollTop = 0) {
  const paragraphs = Array.from({ length: count }, (_, i) => ({ top: i * height, bottom: (i + 1) * height }));
  return { scrollTop, scrollHeight: Math.max(800, count * height), clientHeight: 800, paragraphs };
}
const rule = (markAsReadStrategy) => ({ markAsReadStrategy, markAsReadThreshold: 95, markAsReadParagraphsFromEnd: 3 });
const STRATEGIES = ["PERCENT", "PARAGRAPHS_FROM_END", "AT_END"];

test("a chapter that fits on screen is read when it opens, under every auto-mark setting", () => {
  for (const strategy of STRATEGIES) {
    assert.equal(openingMarksRead(chapterView(6, 40), rule(strategy)), true, strategy);
    assert.equal(openingMarksRead(chapterView(1, 40), rule(strategy)), true, strategy);
  }
});

test("a chapter of several screens is not read when it opens", () => {
  for (const strategy of STRATEGIES) {
    assert.equal(openingMarksRead(chapterView(100, 40), rule(strategy)), false, strategy);
    // One paragraph for the whole chapter is zero from the end at once, but nobody has read it.
    assert.equal(openingMarksRead(chapterView(1, 4000), rule(strategy)), false, strategy);
  }
  // Seven of ten paragraphs are shown in full, so three are left.
  assert.equal(openingMarksRead(chapterView(10, 110), rule("PARAGRAPHS_FROM_END")), true);
  assert.equal(openingMarksRead(chapterView(11, 110), rule("PARAGRAPHS_FROM_END")), false);
  assert.equal(openingMarksRead(chapterView(10, 110), rule("PERCENT")), false);
  assert.equal(openingMarksRead(chapterView(10, 110), rule("AT_END")), false);
});

test("scrolling marks a chapter read where its auto-mark setting says", () => {
  // 100 paragraphs of 40px: 3200px to scroll.
  assert.equal(scrollMarksRead(chapterView(100, 40, 3000), rule("PERCENT")), false);
  assert.equal(scrollMarksRead(chapterView(100, 40, 3040), rule("PERCENT")), true);
  assert.equal(scrollMarksRead(chapterView(100, 40, 3000), rule("PARAGRAPHS_FROM_END")), false);
  assert.equal(scrollMarksRead(chapterView(100, 40, 3040), rule("PARAGRAPHS_FROM_END")), true);
  assert.equal(scrollMarksRead(chapterView(100, 40, 3198), rule("AT_END")), false);
  assert.equal(scrollMarksRead(chapterView(100, 40, 3199), rule("AT_END")), true);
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
