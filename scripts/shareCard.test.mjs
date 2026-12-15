import assert from "node:assert/strict";
import { test } from "node:test";
import { novelStatusLabel, uniqueGenres } from "../src/utils/novelMeta.ts";
import {
  applyShareOptions,
  CARD_HEIGHT,
  CARD_WIDTH,
  DEFAULT_PALETTE,
  ellipsize,
  extractPalette,
  fitGenres,
  layoutShareCard,
  shareCardFileName,
  shareProgress,
  wrapText,
} from "../src/utils/shareCard.ts";

// One unit per UTF-16 code unit, so widths are easy to read.
const chars = (text) => text.length;

test("status labels skip unknown ones", () => {
  assert.equal(novelStatusLabel("ON_HIATUS"), "On hiatus");
  assert.equal(novelStatusLabel("COMPLETED"), "Completed");
  for (const none of ["UNKNOWN", "", null, undefined]) assert.equal(novelStatusLabel(none), null);
});

test("genres are trimmed and listed once whatever their casing", () => {
  assert.deepEqual(uniqueGenres([" Action", "action", "", "Drama"]), ["Action", "Drama"]);
});

test("progress leaves out locked chapters and reaches 100% only when all are read", () => {
  assert.deepEqual(shareProgress(5, 20, 10), { read: 5, total: 10, percent: 50 });
  assert.equal(shareProgress(999, 1000, 0).percent, 99);
  assert.deepEqual(shareProgress(12, 10, 0), { read: 10, total: 10, percent: 100 });
  assert.equal(shareProgress(0, 3, 3), null);
});

test("file names are valid on every system", () => {
  assert.equal(shareCardFileName('Re:Zero / "Arc"  1?'), "ReZero Arc 1.png");
  assert.equal(shareCardFileName("诡秘之主"), "诡秘之主.png");
  assert.equal(shareCardFileName("???"), "Grimoire novel.png");
  assert.equal(shareCardFileName("Wait..."), "Wait.png");
  assert.equal(shareCardFileName("👩‍👩‍👧".repeat(100)), `${"👩‍👩‍👧".repeat(80)}.png`);
});

test("text wraps at words and ends in an ellipsis when it is cut", () => {
  assert.deepEqual(wrapText("the quick  brown\nfox", 10, 3, chars), ["the quick", "brown fox"]);
  assert.deepEqual(wrapText("the quick brown fox jumps", 10, 2, chars), ["the quick", "brown fox…"]);
  assert.deepEqual(wrapText("exactly ten", 11, 1, chars), ["exactly ten"]);
  assert.deepEqual(wrapText("  ", 10, 2, chars), []);
  assert.deepEqual(wrapText("text", 10, 0, chars), []);
});

test("a word wider than the line is split and no text is lost", () => {
  assert.deepEqual(wrapText("abcdefghijkl mn", 5, 9, chars), ["abcde", "fghij", "kl mn"]);
  const long = "Supercalifragilistic expialidocious and more";
  assert.equal(wrapText(long, 7, 99, chars).join("").replace(/\s/g, ""), long.replace(/\s/g, ""));
});

test("Chinese and Japanese break between characters but keep closing punctuation", () => {
  assert.deepEqual(wrapText("蒸汽与机械的浪潮中", 4, 9, chars), ["蒸汽与机", "械的浪潮", "中"]);
  assert.deepEqual(wrapText("蒸汽与机，械的", 4, 9, chars), ["蒸汽与", "机，械的"]);
  assert.deepEqual(wrapText("蒸汽与机械的浪潮中", 4, 1, chars), ["蒸汽与…"]);
});

test("an ellipsis never splits an emoji", () => {
  const family = "👩‍👩‍👧";
  assert.equal(ellipsize(`${family}${family}`, family.length + 2, chars), `${family}…`);
  assert.equal(ellipsize("short", 5, chars), "short");
});

test("genres fill one line with whole names", () => {
  assert.equal(fitGenres(["Action", "Drama", "Fantasy"], 18, chars), "Action · Drama");
  assert.equal(fitGenres(["Slice of Life"], 6, chars), "Slice…");
  assert.equal(fitGenres([], 6, chars), "");
});

const card = {
  title: "A Tale of Two Cities",
  author: "Charles Dickens",
  source: "Library",
  status: "Completed",
  genres: ["Historical", "Drama"],
  synopsis: "It was the best of times. ".repeat(60),
  rating: 9,
  progress: shareProgress(12, 45, 0),
};
const measure = (text, style) => text.length * style.size * 0.5;

const bottomOf = (layout) => {
  const last = layout.text.at(-1);
  return last.y + last.lines.length * last.style.lineHeight;
};

test("the text stays clear of the numbers and the cover inside the card, whatever is shown", () => {
  for (const title of ["I", "An extremely long title that has to wrap ".repeat(6)]) {
    for (const synopsis of [true, false]) {
      for (const rating of [true, false]) {
        for (const progress of [true, false]) {
          for (const aspect of [0.4, 1.5, 3, Number.NaN]) {
            const layout = layoutShareCard(applyShareOptions({ ...card, title }, { synopsis, rating, progress }), aspect, measure);
            const where = JSON.stringify({ title: title.slice(0, 5), synopsis, rating, progress, aspect });
            assert.ok(bottomOf(layout) <= (layout.numbersTop ?? CARD_HEIGHT - 132), where);
            assert.ok(layout.cover.y >= 80 && layout.cover.x >= 80 && layout.cover.height >= 400, where);
            assert.ok(layout.cover.y + layout.cover.height < layout.text[0].y, where);
            for (const block of layout.text) {
              for (const line of block.lines) assert.ok(measure(line, block.style) <= CARD_WIDTH - 160, where);
            }
          }
        }
      }
    }
  }
});

test("switched-off and missing parts are not laid out", () => {
  const off = layoutShareCard(applyShareOptions(card, { synopsis: false, rating: false, progress: false }), 1.5, measure);
  assert.deepEqual(off.text.map((b) => b.role), ["title", "author", "meta", "genres"]);
  assert.equal(off.numbersTop, null);
  assert.equal(off.rating, null);
  assert.equal(off.progress, null);
  const bare = layoutShareCard(
    { title: "", author: null, source: null, status: null, genres: [], synopsis: null, rating: null, progress: null },
    1.5,
    measure,
  );
  assert.deepEqual(bare.text.map((b) => b.lines), [["Untitled"]]);
});

test("the progress bar and rating", () => {
  const layout = layoutShareCard(card, 1.5, measure);
  assert.equal(layout.progress.percent, "26%");
  assert.equal(layout.progress.label, "12 / 45 chapters");
  assert.equal(Math.round(layout.progress.fill), Math.round(920 * 0.26));
  assert.deepEqual(layout.rating, { value: "9", align: "right" });
  // A started novel shows a dot even at 0%; an unread one shows none.
  assert.equal(layoutShareCard({ ...card, progress: shareProgress(1, 500, 0) }, 1.5, measure).progress.fill, 22);
  assert.equal(layoutShareCard({ ...card, progress: shareProgress(0, 500, 0) }, 1.5, measure).progress.fill, 0);
  assert.equal(layoutShareCard({ ...card, progress: null }, 1.5, measure).rating.align, "left");
});

const pixels = (...groups) => groups.flatMap(([count, ...rgba]) => Array.from({ length: count }, () => rgba).flat());

test("the palette takes the artwork's colour, not the white border", () => {
  const palette = extractPalette(pixels([700, 255, 255, 255, 255], [200, 200, 40, 40, 255], [100, 0, 0, 0, 255]));
  assert.deepEqual(palette.top, [116, 23, 23]);
  assert.ok(palette.bottom[0] < palette.top[0]);
  assert.ok(palette.accent[0] > palette.accent[1]);
});

test("the accent stays visible on a dark cover", () => {
  const light = ([r, g, b]) => (0.299 * r + 0.587 * g + 0.114 * b) / 255;
  for (const cover of [
    pixels([900, 20, 10, 34, 255]),
    pixels([600, 20, 10, 34, 255], [300, 70, 40, 100, 255], [60, 220, 120, 200, 255]),
    pixels([900, 0, 0, 0, 255]),
  ]) {
    assert.ok(light(extractPalette(cover).accent) >= 0.49);
  }
});

test("a transparent or empty cover falls back to the default palette", () => {
  assert.equal(extractPalette(pixels([10, 200, 40, 40, 0])), DEFAULT_PALETTE);
  assert.equal(extractPalette([]), DEFAULT_PALETTE);
});
