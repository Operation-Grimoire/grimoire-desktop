import assert from "node:assert/strict";
import { test } from "node:test";
import { quickViewActions } from "../src/utils/quickView.ts";

const view = {
  id: 1, sourceId: "7", novelUrl: "/a", listingUrl: "/a", sourceName: "Source", novel: {}, chapterCount: null, loading: true, error: null,
};

test("a novel can be added only once its chapters are known", () => {
  assert.deepEqual(quickViewActions(view, new Set(), false), {
    inLibrary: false, canToggleLibrary: false, canOpen: true, chapters: null,
  });
  const loaded = quickViewActions({ ...view, chapterCount: 12, loading: false }, new Set(), false);
  assert.equal(loaded.canToggleLibrary, true);
  assert.equal(loaded.chapters, "12 chapters");
  assert.equal(quickViewActions({ ...view, chapterCount: 1 }, new Set(), false).chapters, "1 chapter");
  assert.equal(quickViewActions({ ...view, chapterCount: 0 }, new Set(), false).canToggleLibrary, false);
});

test("a library novel can be removed while its chapters load", () => {
  const actions = quickViewActions(view, new Set(["7:/a"]), false);
  assert.equal(actions.inLibrary, true);
  assert.equal(actions.canToggleLibrary, true);
  // The same address on another source is another novel.
  assert.equal(quickViewActions(view, new Set(["8:/a"]), false).inLibrary, false);
});

test("nothing is offered while the engine is busy", () => {
  const actions = quickViewActions({ ...view, chapterCount: 3 }, new Set(), true);
  assert.equal(actions.canToggleLibrary, false);
  assert.equal(actions.canOpen, false);
});
