/**
 * Guided tours, after Android's ui/tour: plain data the overlay walks through. A step points at an
 * element tagged `data-tour="<target>"`; when that element is not on screen the popover is centered.
 */

export type TourView = "LIBRARY" | "BROWSE" | "READER";

export interface TourStep {
  /** `data-tour` value of the element to point at, or null for a centered popover. */
  target: string | null;
  title: string;
  body: string;
}

export interface GuidedTour {
  id: string;
  title: string;
  description: string;
  /** Bump to offer an updated tour again to people who finished an older one. */
  version: number;
  /** The screen the tour runs on, or null for anywhere with the sidebar. */
  view: TourView | null;
  /** Shown in Settings for tours that cannot open their own screen. */
  hint?: string;
  steps: TourStep[];
}

export const GUIDED_TOURS: GuidedTour[] = [
  {
    id: "welcome",
    title: "Welcome tour",
    description: "The essentials: library, browsing, sources and settings.",
    version: 1,
    view: null,
    steps: [
      { target: null, title: "Welcome to Grimoire", body: "A quick tour of the essentials. It takes about 20 seconds." },
      { target: "nav-library", title: "Your library", body: "Novels you add live here, organised into categories." },
      { target: "nav-updates", title: "New chapters", body: "New chapters from your library show up here after an update." },
      { target: "nav-browse", title: "Browse", body: "Find novels across your installed sources, or search them all at once." },
      {
        target: "nav-extensions",
        title: "Sources & extensions",
        body: "Sources install from here. Repositories decide which extensions are on offer.",
      },
      {
        target: "nav-settings",
        title: "Everything else",
        body: "Appearance, reader defaults, read-aloud, backups and app updates are in Settings.",
      },
      { target: null, title: "You’re all set", body: "Replay any tour from Settings → Guided tours." },
    ],
  },
  {
    id: "library",
    title: "Library tour",
    description: "Searching, filtering, categories and bulk actions.",
    version: 1,
    view: "LIBRARY",
    steps: [
      {
        target: "library-search",
        title: "Find and filter",
        body: "Search your library, then sort and filter it by status, source, rating and more.",
      },
      {
        target: "library-filter",
        title: "Filter & sort",
        body: "Unread, downloaded, completed and other filters, plus the sort order and badges.",
      },
      {
        target: "library-update",
        title: "Check for new chapters",
        body: "Update the whole library, or just the category you’re looking at.",
      },
      {
        target: "library-categories",
        title: "Categories",
        body: "Create and order categories here, then switch between them with the tabs.",
      },
      { target: "library-select", title: "Select several", body: "Select books to move, download, mark or remove them all at once." },
      { target: "library-import", title: "Import books", body: "Add EPUB and TXT files from this computer to read offline." },
    ],
  },
  {
    id: "browse",
    title: "Browse tour",
    description: "Sources, global search and extensions.",
    version: 1,
    view: "BROWSE",
    steps: [
      {
        target: "browse-sources",
        title: "Your sources",
        body: "Pick an installed source to browse its catalog. Sources are grouped by language, as filtered in Extensions.",
      },
      {
        target: "browse-pin",
        title: "Pin favourites",
        body: "Pin the source you are browsing so it stays at the top of the list.",
      },
      {
        target: "browse-search",
        title: "Search everywhere",
        body: "Choose All sources in the source list to search every installed source at once.",
      },
      {
        target: "nav-extensions",
        title: "Manage extensions",
        body: "Install, update and remove sources. A badge appears here when updates are ready.",
      },
    ],
  },
  {
    id: "reader",
    title: "Reader tour",
    description: "Reader controls, appearance and read-aloud.",
    version: 1,
    view: "READER",
    hint: "Starts the next time you open a chapter.",
    steps: [
      {
        target: "reader-settings",
        title: "Make it yours",
        body: "Change the font, text size, spacing, width and colours. Press T to open it.",
      },
      { target: "reader-read-aloud", title: "Read aloud", body: "Listen to the chapter with text-to-speech. Press R to start." },
      { target: "reader-chapters", title: "Chapters", body: "Jump to any chapter of the book. Press C to open the list." },
      { target: "reader-mark-read", title: "Mark as read", body: "Mark this chapter read or unread." },
      {
        target: "reader-next",
        title: "Next chapter",
        body: "Move on at the end of the chapter, or use the arrow keys from anywhere.",
      },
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

export type TourMove = { kind: "step"; run: TourRun } | { kind: "finish" };

/** Next on the last step finishes the tour; Back on the first stays put. */
export function moveTour(run: TourRun, tour: GuidedTour, delta: 1 | -1): TourMove {
  const index = run.index + delta;
  if (index >= tour.steps.length) return { kind: "finish" };
  return { kind: "step", run: { tourId: run.tourId, index: Math.max(0, index) } };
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
