/**
 * Guided tours, after Android's ui/tour: plain data the overlay walks through. A step points at an
 * element tagged `data-tour="<target>"`; a step whose element is not on the page is left out, such as
 * the search and filter steps of an empty library.
 * Text is held as catalog keys and translated when shown.
 */
import type { MessageKey } from "../i18n/en.ts";

export type TourView = "LIBRARY" | "BROWSE" | "READER";

export interface TourStep {
  /** `data-tour` value of the element to point at, or null for a centered popover. */
  target: string | null;
  title: MessageKey;
  body: MessageKey;
}

export interface GuidedTour {
  id: string;
  title: MessageKey;
  /** Bump to offer an updated tour again to people who finished an older one. */
  version: number;
  /** The screen the tour runs on, or null for anywhere with the sidebar. */
  view: TourView | null;
  /** Shown in Settings for tours that cannot open their own screen. */
  hint?: MessageKey;
  steps: TourStep[];
}

export const GUIDED_TOURS: GuidedTour[] = [
  {
    id: "welcome",
    title: "tours.welcome.title",
    version: 1,
    view: null,
    steps: [
      { target: null, title: "tours.welcome.intro.title", body: "tours.welcome.intro.body" },
      { target: "nav-library", title: "tours.welcome.library.title", body: "tours.welcome.library.body" },
      { target: "nav-updates", title: "tours.welcome.updates.title", body: "tours.welcome.updates.body" },
      { target: "nav-browse", title: "tours.welcome.browse.title", body: "tours.welcome.browse.body" },
      { target: "nav-extensions", title: "tours.welcome.extensions.title", body: "tours.welcome.extensions.body" },
      { target: "nav-settings", title: "tours.welcome.settings.title", body: "tours.welcome.settings.body" },
      { target: null, title: "tours.welcome.done.title", body: "tours.welcome.done.body" },
    ],
  },
  {
    id: "library",
    title: "tours.library.title",
    version: 1,
    view: "LIBRARY",
    steps: [
      { target: "library-search", title: "tours.library.search.title", body: "tours.library.search.body" },
      { target: "library-filter", title: "tours.library.filter.title", body: "tours.library.filter.body" },
      { target: "library-update", title: "tours.library.update.title", body: "tours.library.update.body" },
      { target: "library-categories", title: "tours.library.categories.title", body: "tours.library.categories.body" },
      { target: "library-select", title: "tours.library.select.title", body: "tours.library.select.body" },
      { target: "library-import", title: "tours.library.import.title", body: "tours.library.import.body" },
    ],
  },
  {
    id: "browse",
    title: "tours.browse.title",
    version: 2,
    view: "BROWSE",
    steps: [
      { target: "browse-search", title: "tours.browse.search.title", body: "tours.browse.search.body" },
      { target: "browse-sources", title: "tours.browse.sources.title", body: "tours.browse.sources.body" },
      { target: "browse-pin", title: "tours.browse.pin.title", body: "tours.browse.pin.body" },
      { target: "nav-extensions", title: "tours.browse.extensions.title", body: "tours.browse.extensions.body" },
    ],
  },
  {
    id: "reader",
    title: "tours.reader.title",
    version: 1,
    view: "READER",
    hint: "tours.reader.hint",
    steps: [
      { target: "reader-settings", title: "tours.reader.settings.title", body: "tours.reader.settings.body" },
      { target: "reader-read-aloud", title: "tours.reader.readAloud.title", body: "tours.reader.readAloud.body" },
      { target: "reader-chapters", title: "tours.reader.chapters.title", body: "tours.reader.chapters.body" },
      { target: "reader-mark-read", title: "tours.reader.markRead.title", body: "tours.reader.markRead.body" },
      { target: "reader-next", title: "tours.reader.next.title", body: "tours.reader.next.body" },
    ],
  },
];

export function findTour(id: string): GuidedTour | undefined {
  return GUIDED_TOURS.find((tour) => tour.id === id);
}

/** Reads the saved completion map: tour id → version seen, positive integers only. */
export function normalizeCompletedTours(value: unknown): Record<string, number> {
  if (!value || typeof value !== "object" || Array.isArray(value)) return {};
  const out: Record<string, number> = {};
  for (const [id, version] of Object.entries(value as Record<string, unknown>)) {
    if (typeof version === "number" && Number.isInteger(version) && version > 0) out[id] = version;
  }
  return out;
}

/** Finished, and not since replaced by a newer version of the tour. */
export function isTourCompleted(completed: Readonly<Record<string, number>>, tour: GuidedTour): boolean {
  return (completed[tour.id] ?? 0) >= tour.version;
}

export function withTourCompleted(
  completed: Readonly<Record<string, number>>,
  tour: GuidedTour,
): Record<string, number> {
  return { ...completed, [tour.id]: tour.version };
}

/** Forgets one tour, or every tour when `id` is omitted. */
export function withTourReset(completed: Readonly<Record<string, number>>, id?: string): Record<string, number> {
  if (id === undefined) return {};
  const next = { ...completed };
  delete next[id];
  return next;
}

export interface TourRun {
  tourId: string;
  index: number;
}

/** Whether an element tagged `data-tour="<target>"` is on the page. */
export type HasTarget = (target: string) => boolean;

/** Indexes of the steps to show now: those without a target, and those whose element is on the page. */
export function shownSteps(tour: GuidedTour, hasTarget: HasTarget): number[] {
  return tour.steps.flatMap(({ target }, i) => (target === null || hasTarget(target) ? [i] : []));
}

/** Starts a tour on its first shown step, or returns null when there is nothing to show. */
export function beginTour(tour: GuidedTour, hasTarget: HasTarget): TourRun | null {
  const [index] = shownSteps(tour, hasTarget);
  return index === undefined ? null : { tourId: tour.id, index };
}

export type TourMove = { kind: "step"; run: TourRun } | { kind: "finish" };

/** Moves to the next or previous shown step. Next on the last one finishes the tour; Back on the first stays put. */
export function moveTour(run: TourRun, tour: GuidedTour, delta: 1 | -1, hasTarget: HasTarget): TourMove {
  const shown = shownSteps(tour, hasTarget);
  const index = delta > 0 ? shown.find((i) => i > run.index) : shown.filter((i) => i < run.index).pop();
  if (index === undefined) return delta > 0 ? { kind: "finish" } : { kind: "step", run };
  return { kind: "step", run: { tourId: run.tourId, index } };
}

/** Whether a running tour still belongs on `view`; a tour without a screen needs the sidebar. */
export function tourFitsView(tour: GuidedTour, view: string): boolean {
  return tour.view ? tour.view === view : view !== "READER";
}

export interface Rect {
  top: number;
  left: number;
  width: number;
  height: number;
}

export type PopoverSide = "bottom" | "top" | "right" | "left" | "center";

const GAP = 12;
const MARGIN = 12;

/**
 * Places a popover of `size` next to `target` inside `viewport`: below, above, right, then left,
 * whichever fits first, and centered when there is no target or nowhere fits.
 */
export function placePopover(
  target: Rect | null,
  size: { width: number; height: number },
  viewport: { width: number; height: number },
): { top: number; left: number; side: PopoverSide } {
  const clamp = (value: number, max: number) => Math.max(MARGIN, Math.min(value, max - MARGIN));
  const centered = {
    top: Math.max(MARGIN, (viewport.height - size.height) / 2),
    left: Math.max(MARGIN, (viewport.width - size.width) / 2),
    side: "center" as const,
  };
  if (!target || target.width <= 0 || target.height <= 0) return centered;

  const midX = target.left + target.width / 2 - size.width / 2;
  const midY = target.top + target.height / 2 - size.height / 2;
  const bottom = target.top + target.height + GAP;
  const top = target.top - GAP - size.height;
  const right = target.left + target.width + GAP;
  const left = target.left - GAP - size.width;

  if (bottom + size.height <= viewport.height - MARGIN) {
    return { top: bottom, left: clamp(midX, viewport.width - size.width), side: "bottom" };
  }
  if (top >= MARGIN) {
    return { top, left: clamp(midX, viewport.width - size.width), side: "top" };
  }
  if (right + size.width <= viewport.width - MARGIN) {
    return { top: clamp(midY, viewport.height - size.height), left: right, side: "right" };
  }
  if (left >= MARGIN) {
    return { top: clamp(midY, viewport.height - size.height), left, side: "left" };
  }
  return centered;
}
