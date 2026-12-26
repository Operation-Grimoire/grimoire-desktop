import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import {
  contentFitsViewport,
  effectivePlace,
  isTextPlaceLetter,
  lettersBefore,
  measureTopOfPage,
  normalizeProgressFraction,
  offsetOfLetter,
  openingMarksRead,
  progressFractionForScroll,
  READER_TOP_EDGE_PX,
  scrollMarksRead,
  scrollTopForFraction,
  scrollTopForTopOfPage,
  shownPercent,
  storedPlace,
  TEXT_PLACE_UNFINISHED_END,
  TextPlaces,
  utteranceIndexForPlace,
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
  assert.match(source, /scrollTopForTopOfPage\(/);
  assert.match(source, /effectivePlace\(chapterRead,\s*vp\.fraction\)/);
  assert.match(source, /scrollTopForFraction\(place,/);
  assert.match(source, /window\.addEventListener\("blur",\s*flushAndPause\)/);
  assert.match(source, /window\.addEventListener\("pagehide",\s*flushAndPause\)/);
  assert.match(source, /document\.addEventListener\("visibilitychange",\s*onVisibilityChange\)/);
});

test("isTextPlaceLetter matches Kotlin Char.isWhitespace across tricky Unicode characters", () => {
  // Whitespace in Kotlin: ASCII space, NBSP, figure space, narrow NBSP, control separators 0x1C..0x1F
  for (const ws of [" ", "\t", "\n", "\r", "\u00A0", "\u2007", "\u202F", "\u001C", "\u001D", "\u001E", "\u001F", "\u3000"]) {
    assert.equal(isTextPlaceLetter(ws), false, `U+${ws.charCodeAt(0).toString(16)} should be whitespace`);
  }
  // Letters in Kotlin: BOM, zero-width chars, soft hyphen, normal letters
  for (const ch of ["a", "漢", "\uFEFF", "\u200B", "\u200C", "\u200D", "\u2060", "\u00AD"]) {
    assert.equal(isTextPlaceLetter(ch), true, `U+${ch.charCodeAt(0).toString(16)} should be a letter`);
  }
});

test("lettersBefore and offsetOfLetter match TextPlaces worked examples and surrogate pairs", () => {
  assert.equal(lettersBefore("The cat sat.", 12), 10);
  assert.equal(lettersBefore("The cat sat.", 8), 6);
  assert.equal(lettersBefore("The cat\n  sat.", 14), 10);
  assert.equal(lettersBefore("The cat\n  sat.", 10), 6);
  assert.equal(lettersBefore("The cat\u00A0sat.", 12), 10);
  assert.equal(lettersBefore("The cat\u00A0sat.", 8), 6);
  assert.equal(lettersBefore("The cat\u200B sat.", 13), 11);
  assert.equal(lettersBefore("The cat\u200B sat.", 9), 7);
  // Surrogate pair never splits between high and low surrogate.
  const emoji = "A😀B";
  assert.equal(offsetOfLetter(emoji, 1), 1);
  assert.equal(offsetOfLetter(emoji, 2), 1);
  assert.equal(offsetOfLetter(emoji, 3), 3);
});

test("shownPercent rounds down and returns 100 only at >= 1", () => {
  assert.equal(shownPercent(Number.NaN), 0);
  assert.equal(shownPercent(-0.1), 0);
  assert.equal(shownPercent(0), 0);
  assert.equal(shownPercent(0.29), 29);
  assert.equal(shownPercent(0.99999), 99);
  assert.equal(shownPercent(1), 100);
  assert.equal(shownPercent(1.2), 100);
});

test("effectivePlace, storedPlace, and 2-arg shownPercent clear unread-at-1.0 while preserving partial progress", () => {
  assert.equal(effectivePlace(false, 1), 0);
  assert.equal(effectivePlace(false, 1.2), 0);
  assert.equal(effectivePlace(false, TEXT_PLACE_UNFINISHED_END), TEXT_PLACE_UNFINISHED_END);
  assert.equal(effectivePlace(false, 0.42), 0.42);
  assert.equal(effectivePlace(true, 1), 1);

  assert.equal(storedPlace(false, 1), TEXT_PLACE_UNFINISHED_END);
  assert.equal(storedPlace(false, 0.42), 0.42);
  assert.equal(storedPlace(true, 1), 1);

  assert.equal(shownPercent(false, 1), 0);
  assert.equal(shownPercent(false, TEXT_PLACE_UNFINISHED_END), 99);
  assert.equal(shownPercent(false, 0.42), 42);
  assert.equal(shownPercent(true, 1), 100);
});

test("TextPlaces matches Chapter A worked examples for placeAt and topFor", () => {
  const chapterA = [
    { ordinal: 0, kind: "text", text: "a".repeat(100), html: null },
    { ordinal: 1, kind: "text", text: "b".repeat(300), html: null },
    { ordinal: 2, kind: "image", url: "https://example.test/1.png" },
    { ordinal: 3, kind: "separator" },
    { ordinal: 4, kind: "text", text: "c".repeat(100), html: null },
  ];
  const places = new TextPlaces(chapterA);
  assert.equal(places.total, 1000);
  assert.equal(places.placeAt({ kind: "start" }), 0);
  assert.equal(places.placeAt({ kind: "text", ordinal: 0, letter: 0 }), 0);
  assert.equal(places.placeAt({ kind: "text", ordinal: 1, letter: 50 }), 0.15);
  assert.equal(places.placeAt({ kind: "image", ordinal: 2, scrolledPast: 0 }), 0.4);
  assert.equal(places.placeAt({ kind: "image", ordinal: 2, scrolledPast: 0.5 }), 0.65);
  assert.equal(places.placeAt({ kind: "text", ordinal: 3, letter: 0 }), 0.9);
  assert.equal(places.placeAt({ kind: "text", ordinal: 4, letter: 40 }), 0.94);
  assert.equal(places.placeAt({ kind: "end" }), 1);

  assert.deepEqual(places.topFor(0), { kind: "start" });
  assert.deepEqual(places.topFor(0.15), { kind: "text", ordinal: 1, letter: 50 });
  assert.deepEqual(places.topFor(0.377), { kind: "text", ordinal: 1, letter: 277 });
  assert.deepEqual(places.topFor(0.4), { kind: "image", ordinal: 2, scrolledPast: 0 });
  assert.deepEqual(places.topFor(0.65), { kind: "image", ordinal: 2, scrolledPast: 0.5 });
  assert.deepEqual(places.topFor(0.9), { kind: "text", ordinal: 4, letter: 0 });
  assert.deepEqual(places.topFor(0.99999), { kind: "text", ordinal: 4, letter: 99 });
  assert.deepEqual(places.topFor(1), { kind: "end" });
  assert.deepEqual(places.topFor(-0.5), { kind: "start" });
  assert.deepEqual(places.topFor(1.5), { kind: "end" });
  assert.equal(places.topFor(Number.NaN), null);

  // Two-image chapter: second image at top is 0.5.
  const twoImages = new TextPlaces([
    { ordinal: 0, kind: "image", url: "a.png" },
    { ordinal: 1, kind: "image", url: "b.png" },
  ]);
  assert.equal(twoImages.total, 1000);
  assert.equal(twoImages.placeAt({ kind: "image", ordinal: 1, scrolledPast: 0 }), 0.5);
});

test("utteranceIndexForPlace starts read-aloud at the sentence holding letter k and restarts only when finished", () => {
  const pages = [
    { ordinal: 0, kind: "text", text: "a".repeat(100), html: null },
    { ordinal: 1, kind: "text", text: "b".repeat(300), html: null },
    { ordinal: 2, kind: "image", url: "img.png" },
    { ordinal: 3, kind: "text", text: "c".repeat(100), html: null },
  ];
  const utterances = [
    { ordinal: 0, text: "a".repeat(100), letter: 0 },
    { ordinal: 1, text: "b".repeat(150), letter: 0 },
    { ordinal: 1, text: "b".repeat(150), letter: 150 },
    { ordinal: 3, text: "c".repeat(100), letter: 0 },
  ];
  assert.equal(utteranceIndexForPlace(pages, utterances, 0), 0);
  assert.equal(utteranceIndexForPlace(pages, utterances, 0.15), 1);
  assert.equal(utteranceIndexForPlace(pages, utterances, 0.30), 2);
  assert.equal(utteranceIndexForPlace(pages, utterances, 0.65), 3);
  assert.equal(utteranceIndexForPlace(pages, utterances, 1), 0);
});

test("measureTopOfPage and scrollTopForTopOfPage align on the 52px top edge", () => {
  assert.equal(READER_TOP_EDGE_PX, 52);
  const blocks = [
    { offsetTop: 88, offsetHeight: 400, dataset: { ordinal: "0", blockKind: "text" } },
    { offsetTop: 500, offsetHeight: 400, dataset: { ordinal: "1", blockKind: "image" } },
    { offsetTop: 920, offsetHeight: 4, dataset: { ordinal: "2", blockKind: "separator" } },
    { offsetTop: 940, offsetHeight: 600, dataset: { ordinal: "3", blockKind: "text" } },
  ];
  const container = {
    scrollTop: 0,
    scrollHeight: 1600,
    clientHeight: 600,
    getBoundingClientRect: () => ({ top: 0, bottom: 600, height: 600 }),
    querySelectorAll: () => blocks,
    querySelector: (sel) => blocks.find((b) => `[data-ordinal="${b.dataset.ordinal}"]` === sel) ?? null,
  };
  assert.deepEqual(measureTopOfPage(container, { hasMoved: false }), { kind: "start" });
  // Halfway down image (500 + 200 - 52 = 648):
  const imgScroll = scrollTopForTopOfPage(container, { kind: "image", ordinal: 1, scrolledPast: 0.5 });
  assert.equal(imgScroll, 648);
  container.scrollTop = imgScroll;
  assert.deepEqual(measureTopOfPage(container, { hasMoved: true }), { kind: "image", ordinal: 1, scrolledPast: 0.5 });
  // Separator scrolled across edge skips to next block (ordinal 3):
  container.scrollTop = 870; // edge at 922 -> crosses separator 920..924, next block 940
  assert.deepEqual(measureTopOfPage(container, { hasMoved: true }), { kind: "text", ordinal: 3, letter: 0 });
  // End of text visible after moving:
  container.scrollTop = 1000;
  assert.deepEqual(measureTopOfPage(container, { hasMoved: true }), { kind: "end" });
  assert.notEqual(measureTopOfPage(container, { hasMoved: false }).kind, "end");
});
