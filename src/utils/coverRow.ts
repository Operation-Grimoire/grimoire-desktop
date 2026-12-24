/** The narrowest cover in a one-line row, and the space between two. */
export const ROW_COVER_MIN_PX = 108;
export const ROW_GAP_PX = 16;

/** How many covers fit on one line of [width] pixels. */
export function coversPerRow(width: number): number {
  return Math.max(2, Math.floor((width + ROW_GAP_PX) / (ROW_COVER_MIN_PX + ROW_GAP_PX)));
}
