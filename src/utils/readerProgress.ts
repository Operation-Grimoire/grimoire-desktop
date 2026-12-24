/**
 * Pure scroll-fraction helpers for in-chapter reading progress persistence and viewport restoration.
 * Keeps fractions normalized to [0.0, 1.0] across empty/short chapters, rubber-band overscroll,
 * and differing screen sizes/viewports.
 */
import type { DesktopReaderSettings } from "../api/types";

/** The reader's scroll geometry, with its paragraphs top to bottom in the same coordinates. */
export interface ReadingView {
  scrollTop: number;
  scrollHeight: number;
  clientHeight: number;
  paragraphs: { top: number; bottom: number }[];
}

export type MarkAsReadRule = Pick<
  DesktopReaderSettings,
  "markAsReadStrategy" | "markAsReadThreshold" | "markAsReadParagraphsFromEnd"
>;

/** Browsers round the two heights apart, so a chapter that just fits can measure a pixel taller. */
const ROUNDING_PX = 1;

/** Normalizes a raw fraction to [0, 1], or null for missing/non-finite inputs. */
export function normalizeProgressFraction(value: number | null | undefined): number | null {
  if (typeof value !== "number" || !Number.isFinite(value)) return null;
  if (value <= 0) return 0;
  if (value >= 1) return 1;
  return value;
}

/** True when the whole chapter is on screen, so it can never scroll. False while nothing is laid out. */
export function contentFitsViewport(scrollHeight: number, clientHeight: number): boolean {
  return scrollHeight > 0 && clientHeight > 0 && scrollHeight <= clientHeight + ROUNDING_PX;
}

/** Computes a clamped, percentage-quantized [0, 1] reading fraction from scroll geometry. */
export function progressFractionForScroll(
  scrollTop: number,
  scrollHeight: number,
  clientHeight: number,
): number {
  if (!Number.isFinite(scrollTop) || !Number.isFinite(scrollHeight) || !Number.isFinite(clientHeight)) {
    return 0;
  }
  if (contentFitsViewport(scrollHeight, clientHeight)) return 1;
  const maxScroll = scrollHeight - clientHeight;
  if (maxScroll <= 0) return 0;
  const ratio = Math.min(1, Math.max(0, scrollTop / maxScroll));
  const rounded = Math.round(ratio * 100) / 100;
  return rounded === 0 ? 0 : rounded;
}

/** Computes the target scrollTop in pixels for a synced [0, 1] fraction on the current viewport. */
export function scrollTopForFraction(
  fraction: number,
  scrollHeight: number,
  clientHeight: number,
): number {
  const normalized = normalizeProgressFraction(fraction);
  if (normalized == null || !Number.isFinite(scrollHeight) || !Number.isFinite(clientHeight)) {
    return 0;
  }
  const maxScroll = Math.max(0, scrollHeight - clientHeight);
  if (maxScroll <= 0) return 0;
  return Math.round(normalized * maxScroll);
}

/** Whether scrolling to this place marks the chapter read under the reader's setting. */
export function scrollMarksRead(view: ReadingView, rule: MarkAsReadRule): boolean {
  const bottom = view.scrollTop + view.clientHeight;
  switch (rule.markAsReadStrategy) {
    case "PERCENT": {
      const fraction = progressFractionForScroll(view.scrollTop, view.scrollHeight, view.clientHeight);
      return Math.round(fraction * 100) >= rule.markAsReadThreshold;
    }
    case "AT_END":
      return bottom >= view.scrollHeight - ROUNDING_PX;
    case "PARAGRAPHS_FROM_END": {
      const reached = Math.max(1, view.paragraphs.filter((p) => p.top <= bottom).length);
      return view.paragraphs.length - reached <= rule.markAsReadParagraphsFromEnd;
    }
  }
}

/**
 * Whether the chapter counts as read where it opened, before any scrolling: all of it is on screen, or
 * few enough paragraphs are left. A long chapter stored as one paragraph waits for a scroll, so at least
 * one paragraph has to be shown in full.
 */
export function openingMarksRead(view: ReadingView, rule: MarkAsReadRule): boolean {
  if (contentFitsViewport(view.scrollHeight, view.clientHeight)) return true;
  if (rule.markAsReadStrategy !== "PARAGRAPHS_FROM_END") return false;
  const bottom = view.scrollTop + view.clientHeight;
  const shown = view.paragraphs.filter((p) => p.bottom <= bottom).length;
  return shown > 0 && view.paragraphs.length - shown <= rule.markAsReadParagraphsFromEnd;
}
