import assert from "node:assert/strict";
import { test } from "node:test";
import {
  GUIDED_TOURS,
  beginTour,
  findTour,
  isTourCompleted,
  moveTour,
  normalizeCompletedTours,
  placePopover,
  shownSteps,
  tourFitsView,
  withTourCompleted,
  withTourReset,
} from "../src/utils/guidedTours.ts";

const everything = () => true;

test("tours have unique ids and at least one step each", () => {
  const ids = GUIDED_TOURS.map((t) => t.id);
  assert.equal(new Set(ids).size, ids.length);
  for (const tour of GUIDED_TOURS) {
    assert.ok(tour.steps.length > 0, tour.id);
    assert.ok(tour.version >= 1, tour.id);
    for (const step of tour.steps) assert.ok(step.title && step.body, `${tour.id}: ${step.title}`);
  }
  for (const id of ["welcome", "library", "browse", "reader"]) assert.ok(findTour(id), id);
  assert.equal(findTour("nope"), undefined);
});

test("Next walks to the end and finishes; Back stays on the first step", () => {
  const tour = findTour("browse");
  let run = { tourId: tour.id, index: 0 };
  assert.deepEqual(moveTour(run, tour, -1, everything), { kind: "step", run });
  for (let i = 1; i < tour.steps.length; i++) {
    const move = moveTour(run, tour, 1, everything);
    assert.equal(move.kind, "step");
    run = move.run;
    assert.equal(run.index, i);
  }
  assert.deepEqual(moveTour(run, tour, 1, everything), { kind: "finish" });
  assert.deepEqual(moveTour(run, tour, -1, everything), { kind: "step", run: { tourId: tour.id, index: run.index - 1 } });
});

test("a tour skips steps whose control is not on the page", () => {
  const tour = findTour("library");
  // An empty library has no search, filters, update button, categories or Select item: only Import.
  const onEmpty = (target) => target === "library-import";
  assert.deepEqual(shownSteps(tour, onEmpty).map((i) => tour.steps[i].target), ["library-import"]);
  const only = beginTour(tour, onEmpty);
  assert.equal(tour.steps[only.index].target, "library-import");
  assert.deepEqual(moveTour(only, tour, 1, onEmpty), { kind: "finish" });
  assert.deepEqual(moveTour(only, tour, -1, onEmpty), { kind: "step", run: only });

  // A gap in the middle is stepped over in both directions.
  const noCategories = (target) => target !== "library-categories";
  const update = tour.steps.findIndex((s) => s.target === "library-update");
  const select = tour.steps.findIndex((s) => s.target === "library-select");
  const at = (index) => ({ tourId: "library", index });
  assert.deepEqual(moveTour(at(update), tour, 1, noCategories), { kind: "step", run: at(select) });
  assert.deepEqual(moveTour(at(select), tour, -1, noCategories), { kind: "step", run: at(update) });

  assert.equal(beginTour(tour, () => false), null, "nothing to point at, nothing floats");
  // Steps meant to be centered always show.
  const welcome = findTour("welcome");
  assert.deepEqual(shownSteps(welcome, () => false), [0, welcome.steps.length - 1]);
});

test("completion is stored per tour and version, and can be reset", () => {
  const library = findTour("library");
  const reader = findTour("reader");
  let done = withTourCompleted({}, library);
  assert.equal(isTourCompleted(done, library), true);
  assert.equal(isTourCompleted(done, reader), false);
  assert.equal(isTourCompleted({ library: library.version - 1 }, library), false);
  done = withTourCompleted(done, reader);
  assert.deepEqual(Object.keys(withTourReset(done, "library")), ["reader"]);
  assert.deepEqual(withTourReset(done), {});
  assert.equal(isTourCompleted(done, library), true, "resetting returns a copy");
});

test("saved completion is read defensively", () => {
  assert.deepEqual(normalizeCompletedTours(null), {});
  assert.deepEqual(normalizeCompletedTours([1, 2]), {});
  assert.deepEqual(normalizeCompletedTours({ a: 1, b: "2", c: 0, d: 1.5, e: -1, f: 3 }), { a: 1, f: 3 });
});

test("tours stay on their own screen; sidebar tours avoid the reader", () => {
  assert.equal(tourFitsView(findTour("library"), "LIBRARY"), true);
  assert.equal(tourFitsView(findTour("library"), "BROWSE"), false);
  assert.equal(tourFitsView(findTour("welcome"), "SETTINGS"), true);
  assert.equal(tourFitsView(findTour("welcome"), "READER"), false);
  assert.equal(tourFitsView(findTour("reader"), "READER"), true);
});

test("the popover goes below, above, beside, or centered when nothing fits", () => {
  const viewport = { width: 1000, height: 700 };
  const size = { width: 300, height: 150 };
  assert.equal(placePopover(null, size, viewport).side, "center");
  assert.equal(placePopover({ top: 10, left: 10, width: 0, height: 0 }, size, viewport).side, "center");

  const below = placePopover({ top: 40, left: 900, width: 80, height: 30 }, size, viewport);
  assert.equal(below.side, "bottom");
  assert.equal(below.top, 82);
  assert.ok(below.left + size.width <= viewport.width - 12, "kept inside the window");

  assert.equal(placePopover({ top: 600, left: 400, width: 80, height: 40 }, size, viewport).side, "top");
  const beside = placePopover({ top: 100, left: 20, width: 180, height: 520 }, size, viewport);
  assert.equal(beside.side, "right");
  assert.equal(placePopover({ top: 100, left: 600, width: 380, height: 520 }, size, viewport).side, "left");
  assert.equal(placePopover({ top: 0, left: 0, width: 1000, height: 700 }, size, viewport).side, "center");
});
