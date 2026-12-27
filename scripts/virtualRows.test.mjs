import assert from "node:assert/strict";
import { test } from "node:test";
import { Virtualizer } from "@tanstack/react-virtual";
import { GRID_GAP, historyRows, libraryLayout, libraryRows } from "../src/utils/virtualRows.ts";
import { groupUpdatesByDay, updateRows } from "../src/utils/updateFilters.ts";
import { createDayLabel } from "../src/utils/timeLabels.ts";

// Adding fractional row heights can differ slightly from multiplying by the row count.
function assertPixels(actual, expected) {
  assert.ok(Math.abs(actual - expected) < 1e-6, `expected ${expected}px, got ${actual}px`);
}

// Exercise the installed virtualizer with real row estimates, including a deep offset after resizing.
function checkRange(rows, offset, gap = 0, overscan = 10) {
  const viewport = 696;
  const v = new Virtualizer({
    count: rows.length, getScrollElement: () => null, getItemKey: (i) => rows[i].key,
    estimateSize: (i) => rows[i].height, initialRect: { width: 1000, height: viewport },
    initialOffset: offset, scrollMargin: 8, gap, overscan,
  });
  const items = v.getVirtualItems();
  const first = items[0];
  const last = items.at(-1);
  assert.ok(first.index >= 0 && last.index < rows.length);
  assert.ok(items.length <= Math.ceil(viewport / Math.min(...rows.map((row) => row.height))) + 2 * overscan + 1);
  assert.ok(first.start <= offset + 8);
  assert.ok(last.end >= offset + viewport || last.index === rows.length - 1);
  if (!offset) assert.equal(first.index, 0);
  if (offset + viewport >= v.getTotalSize() + 8) assert.equal(last.key, rows.at(-1).key);
  for (let i = 1; i < items.length; i++) {
    assert.equal(items[i].index, items[i - 1].index + 1);
    assertPixels(items[i].start, items[i - 1].end + gap);
  }
  return v.getTotalSize();
}

test("2,000 books keep CSS breakpoints, order, range and final partial row through grid and list resizes", () => {
  const books = Array.from({ length: 2000 }, (_, i) => i);
  for (const min of [122, 146, 178]) {
    const threshold = min * 6 + 16 * 5;
    assert.equal(libraryLayout(threshold - 0.5, min).columns, 5);
    assert.equal(libraryLayout(threshold, min).columns, 6);
    assert.equal(libraryLayout(0, min).columns, 1);
  }
  let previousEnd = 0;
  for (const [width, min, expected] of [[997, 146, 6], [497, 146, 3], [497, null, 1], [997, 178, 5], [997, 122, 7]]) {
    const { columns, height } = libraryLayout(width, min);
    assert.equal(columns, expected);
    const chunks = libraryRows(books, columns);
    assert.equal(chunks.length, Math.ceil(books.length / columns));
    assert.deepEqual(chunks.flat(), books);
    assert.equal(chunks.at(-1).length, books.length % columns || columns);
    const rows = chunks.map((items) => ({ key: items[0], height }));
    const check = (offset) => checkRange(rows, offset, min ? GRID_GAP : 0, min ? 3 : 8);
    const total = check(0);
    const expectedHeight = rows.length * height + (rows.length - 1) * (min ? GRID_GAP : 0);
    assertPixels(total, expectedHeight);
    check(previousEnd);
    check(total / 2);
    previousEnd = total - 696 + 8;
    check(previousEnd);
  }
  assert.deepEqual(libraryRows([], 3), []);
});

test("5,100 history entries retain day headers and stable identities through collapse and deletion", () => {
  const groups = Array.from({ length: 51 }, (_, day) => [String(day), Array.from({ length: 100 }, (_, i) => day * 100 + i)]);
  const rows = historyRows(groups, new Set(["0", "25"]), String);
  assert.equal(rows.length, 4951);
  assert.equal(rows[0].kind, "day");
  assert.equal(rows[1].day, "1");
  assert.equal(rows[2].entry, 100);
  assert.equal(rows.at(-1).entry, 5099);
  assert.equal(new Set(rows.map((row) => row.key)).size, rows.length);
  const total = checkRange(rows, 0);
  checkRange(rows, total / 2);
  checkRange(rows, total - 688);
  groups[1][1].shift();
  assert.equal(historyRows(groups, new Set(["0"]), String)[2].key, rows[3].key);
});

test("10,200 updates collapse per day and source, retaining all filtered entries for group actions", () => {
  const entries = Array.from({ length: 10200 }, (_, id) => ({
    id, sourceId: String(id % 2), novelUrl: "/same", foundAt: id < 5100 ? 1 : 2,
  }));
  const days = groupUpdatesByDay(entries, String);
  const collapsed = updateRows(days, new Set());
  assert.equal(collapsed.length, 2 + 4 * (1 + 3 + 1));
  const toggles = collapsed.filter((row) => row.kind === "toggle");
  assert.equal(new Set(toggles.map((row) => row.key)).size, 4);
  assert.equal(toggles[0].remaining, 2547);
  assert.equal(collapsed[1].group.entries.length, 2550);
  assert.equal(updateRows(days, new Set([toggles[0].key])).length, collapsed.length + 2547);
  const rows = updateRows(days, new Set(toggles.map((row) => row.key)));
  assert.equal(rows.length, entries.length + 10);
  assert.equal(rows.at(-2).entry.id, entries.length - 1);
  const total = checkRange(rows, 0);
  checkRange(rows, total / 2);
  checkRange(rows, total - 688);
});

test("a single day with 10,001 different novels keeps first-seen order without a toggle", () => {
  const entries = Array.from({ length: 10001 }, (_, id) => ({
    id, sourceId: "7", novelUrl: String(id), foundAt: 1700000000000 + id,
  }));
  const rows = updateRows(groupUpdatesByDay(entries, createDayLabel("en")), new Set());
  assert.equal(rows.length, 20003);
  assert.equal(rows.at(-1).entry.id, 10000);
  checkRange(rows, checkRange(rows, 0) - 688);
});
