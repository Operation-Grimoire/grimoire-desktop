export interface Size {
  width: number;
  height: number;
}

export interface Point {
  x: number;
  y: number;
}

export interface ImageLayout {
  /** Rendered CSS width of the image. */
  width: number;
  /** Rendered CSS height of the image. */
  height: number;
  /** Layout width of the scroll stage inside the viewport (>= viewport.width). */
  stageWidth: number;
  /** Layout height of the scroll stage inside the viewport (>= viewport.height). */
  stageHeight: number;
  /** Horizontal offset of the image inside the stage (>= inset; centered only when width fits). */
  offsetX: number;
  /** Vertical offset of the image inside the stage (>= inset; centered only when height fits). */
  offsetY: number;
  /** Maximum scrollLeft value (>= 0). */
  maxScrollLeft: number;
  /** Maximum scrollTop value (>= 0). */
  maxScrollTop: number;
  /** True when the image overflows the viewport on either axis and can be panned. */
  pannable: boolean;
}

export interface PanSession {
  pointerId: number;
  startClientX: number;
  startClientY: number;
  startScrollLeft: number;
  startScrollTop: number;
  moved: boolean;
}

/** Breathing room around the image in fit mode and around zoomed edges so corner markers stay reachable. */
export const VIEWPORT_INSET_PX = 24;
/** Minimum enlargement relative to fit mode when zoomed; oversized images still reach at least 1:1 native pixels. */
export const ZOOM_MIN_MULTIPLIER = 1.5;
/** Pointer travel required before a press becomes a pan gesture and suppresses the following click. */
export const DRAG_THRESHOLD_PX = 4;
/** Step in CSS pixels for keyboard arrow panning inside a zoomed lightbox viewport. */
export const KEYBOARD_PAN_STEP_PX = 80;

export function clamp(value: number, min: number, max: number): number {
  if (!Number.isFinite(value)) return min;
  if (max < min) return min;
  return Math.min(max, Math.max(min, value));
}

/**
 * Computes explicit CSS layout dimensions for fit and zoomed modes.
 * Centers an axis ONLY when the rendered image fits within the viewport on that axis, so overflowing
 * start/end edges (e.g. 4000x800 panoramas or 800x4000 tall illustrations) never fall into negative
 * unreachable scroll space.
 */
export function computeImageLayout(
  natural: Size,
  viewport: Size,
  zoomed: boolean,
  inset: number = VIEWPORT_INSET_PX,
): ImageLayout {
  const safeNatW = Number.isFinite(natural.width) && natural.width > 0 ? natural.width : 1;
  const safeNatH = Number.isFinite(natural.height) && natural.height > 0 ? natural.height : 1;
  const safeViewW = Number.isFinite(viewport.width) && viewport.width > 0 ? viewport.width : 1;
  const safeViewH = Number.isFinite(viewport.height) && viewport.height > 0 ? viewport.height : 1;
  const safeInset = Math.max(0, Math.min(inset, Math.floor((Math.min(safeViewW, safeViewH) - 1) / 2)));

  const availW = Math.max(1, safeViewW - safeInset * 2);
  const availH = Math.max(1, safeViewH - safeInset * 2);
  const fitScale = Math.min(1, availW / safeNatW, availH / safeNatH);
  const scale = zoomed ? Math.max(1, fitScale * ZOOM_MIN_MULTIPLIER) : fitScale;

  const width = Math.max(1, Math.round(safeNatW * scale));
  const height = Math.max(1, Math.round(safeNatH * scale));
  const stageWidth = Math.max(safeViewW, width + safeInset * 2);
  const stageHeight = Math.max(safeViewH, height + safeInset * 2);
  const offsetX = Math.round((stageWidth - width) / 2);
  const offsetY = Math.round((stageHeight - height) / 2);
  const maxScrollLeft = Math.max(0, stageWidth - safeViewW);
  const maxScrollTop = Math.max(0, stageHeight - safeViewH);

  return {
    width,
    height,
    stageWidth,
    stageHeight,
    offsetX,
    offsetY,
    maxScrollLeft,
    maxScrollTop,
    pannable: maxScrollLeft > 0 || maxScrollTop > 0,
  };
}

/** Clamps a scroll offset into valid `[0, maxScroll]` bounds for [layout]. */
export function clampScroll(scroll: Point, layout: Pick<ImageLayout, "maxScrollLeft" | "maxScrollTop">): Point {
  return {
    x: Math.round(clamp(scroll.x, 0, layout.maxScrollLeft)),
    y: Math.round(clamp(scroll.y, 0, layout.maxScrollTop)),
  };
}

/** Shifts a scroll offset by [delta] and clamps cleanly to [layout] bounds (for keyboard panning). */
export function panByOffset(
  scroll: Point,
  delta: Point,
  layout: Pick<ImageLayout, "maxScrollLeft" | "maxScrollTop">,
): Point {
  return clampScroll({ x: scroll.x + delta.x, y: scroll.y + delta.y }, layout);
}

/**
 * Normalized `[0, 1] x [0, 1]` point on the image currently positioned under [anchor] in the viewport
 * (default: viewport center). Used to keep the reader's viewed spot steady across zoom and resize.
 */
export function viewedImageFraction(
  scroll: Point,
  layout: Pick<ImageLayout, "width" | "height" | "offsetX" | "offsetY">,
  viewport: Size,
  anchor?: Point,
): Point {
  const ax = anchor ? anchor.x : viewport.width / 2;
  const ay = anchor ? anchor.y : viewport.height / 2;
  const imageX = scroll.x + ax - layout.offsetX;
  const imageY = scroll.y + ay - layout.offsetY;
  return {
    x: clamp(layout.width > 0 ? imageX / layout.width : 0.5, 0, 1),
    y: clamp(layout.height > 0 ? imageY / layout.height : 0.5, 0, 1),
  };
}

/** Scroll position that places [fraction] of the image under [anchor] (default: viewport center), clamped cleanly. */
export function scrollForViewedFraction(
  fraction: Point,
  layout: Pick<ImageLayout, "width" | "height" | "offsetX" | "offsetY" | "maxScrollLeft" | "maxScrollTop">,
  viewport: Size,
  anchor?: Point,
): Point {
  const ax = anchor ? anchor.x : viewport.width / 2;
  const ay = anchor ? anchor.y : viewport.height / 2;
  const targetX = layout.offsetX + clamp(fraction.x, 0, 1) * layout.width - ax;
  const targetY = layout.offsetY + clamp(fraction.y, 0, 1) * layout.height - ay;
  return clampScroll({ x: targetX, y: targetY }, layout);
}

/** Starts a drag-to-pan pointer session. */
export function beginPan(pointerId: number, client: Point, scroll: Point): PanSession {
  return {
    pointerId,
    startClientX: client.x,
    startClientY: client.y,
    startScrollLeft: scroll.x,
    startScrollTop: scroll.y,
    moved: false,
  };
}

/** Advances an active pan session, entering drag mode once pointer travel meets [threshold]. */
export function updatePan(
  session: PanSession,
  client: Point,
  layout: Pick<ImageLayout, "maxScrollLeft" | "maxScrollTop">,
  threshold: number = DRAG_THRESHOLD_PX,
): { session: PanSession; scroll: Point } {
  const dx = client.x - session.startClientX;
  const dy = client.y - session.startClientY;
  const moved = session.moved || Math.hypot(dx, dy) >= threshold;
  const nextSession = moved === session.moved ? session : { ...session, moved };
  if (!moved) {
    return {
      session: nextSession,
      scroll: clampScroll({ x: session.startScrollLeft, y: session.startScrollTop }, layout),
    };
  }
  return {
    session: nextSession,
    scroll: clampScroll({ x: session.startScrollLeft - dx, y: session.startScrollTop - dy }, layout),
  };
}

/** Ends a pan session on pointer up; suppresses the trailing synthetic click only if the pointer actually dragged. */
export function finishPan(session: PanSession | null): { suppressClick: boolean } {
  return { suppressClick: Boolean(session?.moved) };
}

/** Cancels a pan session on pointercancel or lostpointercapture without leaving dragging stuck. */
export function cancelPan(session: PanSession | null): { suppressClick: boolean } {
  return { suppressClick: Boolean(session?.moved) };
}
