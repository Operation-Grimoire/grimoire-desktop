/**
 * Pure scroll-fraction helpers for in-chapter reading progress persistence and viewport restoration.
 * Keeps fractions normalized to [0.0, 1.0] across empty/short chapters, rubber-band overscroll,
 * and differing screen sizes/viewports.
 */

/** Normalizes a raw fraction to [0, 1], or null for missing/non-finite inputs. */
export function normalizeProgressFraction(value: number | null | undefined): number | null {
  if (typeof value !== "number" || !Number.isFinite(value)) return null;
  if (value <= 0) return 0;
  if (value >= 1) return 1;
  return value;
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
