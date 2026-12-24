import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { tEnglish } from "../src/i18n/runtime.ts";
import { removalBook, removalQuestion, removeBooks, UNDO_MS } from "../src/utils/libraryRemoval.ts";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");
const novel = { sourceId: "42", novelUrl: "/a", title: "Star Road" };
const other = { sourceId: "42", novelUrl: "/b", title: "Moon Road" };
const epub = { sourceId: "0", novelUrl: "epub:sha256:aaa", title: "Moby Dick" };
const txt = { sourceId: "0", novelUrl: "txt:sha256:bbb", title: "Notes" };
const account = (inCloud) => ({
  email: "reader@example.org",
  syncStatus: "synced",
  bookLocker: { maxFileBytes: 1, files: { [epub.novelUrl]: { local: true, inCloud, keptLocal: false } } },
});
const ask = (books, cloud) => removalQuestion(books, cloud, tEnglish);

test("a novel from a source goes at once, signed in or not", () => {
  assert.equal(ask([novel], undefined), null);
  assert.equal(ask([novel], account(true)), null);
  assert.equal(ask([novel, other], account(true)), null);
  assert.equal(ask([], account(true)), null);
});

test("an imported book asks first and says what it leaves", () => {
  const title = "Remove Moby Dick?";
  assert.deepEqual(ask([epub], account(true)), {
    title,
    message: "It will leave your library on all your devices. Its file stays in your Book Locker.",
  });
  // Not uploaded: nothing is promised about a file.
  const everywhere = { title, message: "It will leave your library on all your devices." };
  assert.deepEqual(ask([epub], account(false)), everywhere);
  assert.deepEqual(ask([epub], { ...account(true), bookLocker: undefined }), everywhere);
  // Signed out nothing reaches another device, whatever the last account had.
  const here = { title, message: "It will leave your library." };
  assert.deepEqual(ask([epub], undefined), here);
  assert.deepEqual(ask([epub], { ...account(true), email: undefined }), here);
});

test("one imported book among several novels is enough to ask, once", () => {
  assert.deepEqual(ask([novel, epub, txt], account(true)), {
    title: "Remove 3 novels from library?",
    message: "Imported books: 2. They will leave your library on all your devices. Files in your Book Locker stay there.",
  });
  assert.equal(ask([novel, txt], account(true)).message, "Imported books: 1. They will leave your library on all your devices.");
  assert.equal(ask([novel, epub], undefined).message, "Imported books: 1. They will leave your library.");
});

function engine(fail) {
  const calls = [];
  const toasts = [];
  return {
    calls,
    toasts,
    tools: {
      rpc: async (method, params) => {
        calls.push([method, params]);
        if (fail) throw new Error("locked");
      },
      showToast: (...toast) => toasts.push(toast),
      t: tEnglish,
    },
  };
}

test("Undo puts back exactly what was removed", async () => {
  const { calls, toasts, tools } = engine();
  await removeBooks([novel], true, tools);
  const books = [{ sourceId: "42", novelUrl: "/a" }];
  assert.deepEqual(calls, [["removeFromLibrary", { books }]]);
  const [[message, tone, duration, action]] = toasts;
  assert.deepEqual([message, tone, duration, action.label], ["Removed from library", "info", UNDO_MS, "Undo"]);
  action.onClick();
  assert.deepEqual(calls[1], ["restoreToLibrary", { books }]);

  await removeBooks([novel, other], true, tools);
  assert.equal(toasts[1][0], "Removed 2 novels");
  toasts[1][3].onClick();
  assert.equal(calls[3][1].books.length, 2);
});

test("after a question there is no Undo, and a refused removal says nothing went", async () => {
  const { toasts, tools } = engine();
  await removeBooks([epub], false, tools);
  assert.deepEqual(toasts, [["Removed from library", "info"]]);
  const refused = engine(true);
  await removeBooks([novel], true, refused.tools);
  assert.deepEqual(refused.toasts, []);
});

test("every place that removes novels goes the same way", () => {
  for (const file of ["src/views/BookDetailView.tsx", "src/views/LibraryView.tsx", "src/components/NovelQuickViewSheet.tsx"]) {
    const source = read(file);
    assert.match(source, /const removal = useLibraryRemoval\(/, file);
    assert.match(source, /\{removal\.dialog\}/, file);
    assert.doesNotMatch(source, /rpc\("(bulkR|r)emoveFromLibrary"/, file);
  }
  // Adding stays as it was.
  assert.match(read("src/components/NovelQuickViewSheet.tsx"), /rpc\("setQuickViewLibrary", \{ inLibrary: true \}\)/);
  assert.match(read("src/views/LibraryView.tsx"), /removal\.remove\(selectedBooks\.map\(removalBook\)/);
  assert.deepEqual(removalBook({ sourceId: "42", novelUrl: "/a", novel: { title: "Star Road" }, favorite: true }), novel);
});
