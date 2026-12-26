/**
 * Reading-place helpers matching `io.grimoire.reading.place.TextPlaces` (screen-size-independent
 * non-whitespace letter counting at the 52px top edge) alongside scroll-geometry helpers kept
 * for auto-mark-as-read (which still looks at the bottom of the screen).
 */
import type { DesktopReaderSettings, ReaderPage, TopOfPage } from "../api/types";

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

/** Constant height of the floating reader top bar, whether chrome is visible or hidden. */
export const READER_TOP_EDGE_PX = 52;

/** Letter weight of an inline image, matching `TextPlaces.IMAGE` in reading-core. */
export const TEXT_PLACE_IMAGE_WEIGHT = 500;

/**
 * Stored just below 1 when the end of the text is on screen while the chapter is still unread,
 * matching `TextPlaces.UNFINISHED_END` in reading-core so exact `1.0` with `read = false`
 * unambiguously means a finished chapter that was marked unread.
 */
export const TEXT_PLACE_UNFINISHED_END = 0.9999;

/** How long a one-screen chapter stays wholly visible in front before leaving marks its place finished. */
export const ONE_SCREEN_READ_MS = 3000;

/** Browsers round the two heights apart, so a chapter that just fits can measure a pixel taller. */
const ROUNDING_PX = 1;

/**
 * Matches Kotlin's `!Char.isWhitespace()` across all UTF-16 code units:
 * no-break space (U+00A0) and control separators (U+001C..U+001F) are whitespace;
 * zero-width space (U+200B) and BOM (U+FEFF) are letters.
 */
export function isTextPlaceLetter(ch: string): boolean {
  return ch === "\uFEFF" || !/[\s\u001C-\u001F]/.test(ch);
}

/** Number of non-whitespace UTF-16 units in `text` before `offset`. */
export function lettersBefore(text: string, offset: number): number {
  const end = Math.max(0, Math.min(text.length, Math.floor(offset)));
  let count = 0;
  for (let i = 0; i < end; i++) {
    if (isTextPlaceLetter(text[i])) count++;
  }
  return count;
}

/** UTF-16 offset of the `letter`-th non-whitespace unit (0-based), never splitting a surrogate pair. */
export function offsetOfLetter(text: string, letter: number): number {
  let left = Math.max(0, Math.floor(letter));
  let last = 0;
  for (let i = 0; i < text.length; i++) {
    if (!isTextPlaceLetter(text[i])) continue;
    last = i;
    if (left-- === 0) break;
  }
  if (last > 0) {
    const code = text.charCodeAt(last);
    const prev = text.charCodeAt(last - 1);
    if (code >= 0xdc00 && code <= 0xdfff && prev >= 0xd800 && prev <= 0xdbff) {
      return last - 1;
    }
  }
  return last;
}

/**
 * The effective reading place for opening, Continue and percentages: an unread chapter whose
 * stored place is finished (`>= 1`) counts as `0` (the start). Matches `effectivePlace` in reading-core.
 */
export function effectivePlace(read: boolean, place: number): number {
  return !read && Number.isFinite(place) && place >= 1 ? 0 : place;
}

/**
 * The reading place to store while scrolling or finishing: exact `1` is reserved for a read
 * chapter, so an unread chapter at the bottom stores `TEXT_PLACE_UNFINISHED_END` (`0.9999`).
 * Matches `storedPlace` in reading-core.
 */
export function storedPlace(read: boolean, place: number): number {
  return !read && Number.isFinite(place) && place >= 1 ? TEXT_PLACE_UNFINISHED_END : place;
}

/** Whole percent shown for `place`: rounded down, with 100 only at `>= 1`. */
export function shownPercent(place: number): number;
/** Whole percent shown for `place`, applying `effectivePlace` so an unread finished chapter shows 0. */
export function shownPercent(read: boolean, place: number): number;
export function shownPercent(first: number | boolean, second?: number): number {
  const place = typeof first === "boolean" ? effectivePlace(first, second ?? 0) : first;
  if (!Number.isFinite(place) || place <= 0) return 0;
  if (place >= 1) return 100;
  return Math.min(99, Math.floor(place * 100 + 1e-5));
}

/** JS twin of `io.grimoire.reading.place.TextPlaces`. */
export class TextPlaces {
  readonly pages: readonly ReaderPage[];
  private readonly before: number[];
  private readonly byOrdinal: Map<number, number>;

  constructor(pages: readonly ReaderPage[]) {
    this.pages = pages;
    this.before = new Array<number>(pages.length + 1);
    this.before[0] = 0;
    this.byOrdinal = new Map();
    for (let i = 0; i < pages.length; i++) {
      const page = pages[i];
      this.byOrdinal.set(page.ordinal, i);
      const weight =
        page.kind === "text"
          ? lettersBefore(page.text, page.text.length)
          : page.kind === "image"
            ? TEXT_PLACE_IMAGE_WEIGHT
            : 0;
      this.before[i + 1] = this.before[i] + weight;
    }
  }

  get total(): number {
    return this.before[this.pages.length];
  }

  beforeOrdinal(ordinal: number): number {
    const idx = this.byOrdinal.get(ordinal);
    return idx == null ? 0 : this.before[idx];
  }

  placeAt(top: TopOfPage): number {
    if (top.kind === "end") return 1;
    if (this.total <= 0 || top.kind === "start") return 0;
    const idx = this.byOrdinal.get(top.ordinal);
    if (idx == null) return 0;
    const size = this.before[idx + 1] - this.before[idx];
    let inside = 0;
    if (top.kind === "text") {
      inside = Math.max(0, Math.min(size, Math.floor(top.letter)));
    } else {
      const ratio = Number.isFinite(top.scrolledPast) ? Math.max(0, Math.min(1, top.scrolledPast)) : 0;
      inside = Math.floor(ratio * TEXT_PLACE_IMAGE_WEIGHT);
    }
    const passed = Math.min(this.total - 1, this.before[idx] + Math.min(size, inside));
    return passed / this.total;
  }

  topFor(place: number): TopOfPage | null {
    if (!Number.isFinite(place)) return null;
    if (place >= 1) return { kind: "end" };
    if (this.total <= 0) return { kind: "start" };
    const passed = Math.min(this.total - 1, Math.round(Math.max(0, place) * this.total));
    if (passed <= 0) return { kind: "start" };
    let lo = 0;
    let hi = this.pages.length - 1;
    while (lo < hi) {
      const mid = (lo + hi + 1) >>> 1;
      if (this.before[mid] <= passed) lo = mid;
      else hi = mid - 1;
    }
    while (lo + 1 < this.pages.length && this.before[lo + 1] <= passed) lo++;
    const page = this.pages[lo];
    const inside = passed - this.before[lo];
    if (page.kind === "text") return { kind: "text", ordinal: page.ordinal, letter: inside };
    return { kind: "image", ordinal: page.ordinal, scrolledPast: inside / TEXT_PLACE_IMAGE_WEIGHT };
  }
}

/** Utterance index holding letter `k` for `place`, restarting at 0 only for `<= 0` or `>= 1`. */
export function utteranceIndexForPlace(
  pages: readonly ReaderPage[],
  utterances: readonly { ordinal: number; text: string; letter?: number }[],
  place: number,
): number {
  if (utterances.length === 0 || !Number.isFinite(place) || place <= 0 || place >= 1) return 0;
  const places = new TextPlaces(pages);
  if (places.total <= 0) return 0;
  const top = places.topFor(place);
  if (!top || top.kind === "start" || top.kind === "end") return 0;
  if (top.kind === "image") {
    const after = utterances.findIndex((u) => u.ordinal > top.ordinal);
    return after >= 0 ? after : utterances.length - 1;
  }
  let match = 0;
  for (let i = 0; i < utterances.length; i++) {
    const u = utterances[i];
    const letter = u.letter ?? 0;
    if (u.ordinal < top.ordinal || (u.ordinal === top.ordinal && letter <= top.letter)) {
      match = i;
    } else {
      break;
    }
  }
  return match;
}

interface BoxRect {
  top: number;
  bottom: number;
  height: number;
}

function blockRectOf(block: HTMLElement, container: HTMLElement, containerRect: BoxRect): BoxRect {
  if (typeof block.getBoundingClientRect === "function") {
    const r = block.getBoundingClientRect();
    return { top: r.top, bottom: r.bottom, height: r.height ?? r.bottom - r.top };
  }
  const top = containerRect.top + block.offsetTop - container.scrollTop;
  const height = block.offsetHeight ?? 0;
  return { top, bottom: top + height, height };
}

function charRectOf(textNode: Text, offset: number): BoxRect | null {
  const doc = textNode.ownerDocument;
  if (!doc || typeof doc.createRange !== "function") return null;
  const text = textNode.data;
  const code = text.charCodeAt(offset);
  const next = offset + 1 < text.length ? text.charCodeAt(offset + 1) : 0;
  const end = code >= 0xd800 && code <= 0xdbff && next >= 0xdc00 && next <= 0xdfff ? offset + 2 : offset + 1;
  const range = doc.createRange();
  range.setStart(textNode, offset);
  range.setEnd(textNode, Math.min(text.length, end));
  const rects = range.getClientRects?.();
  const rect = rects && rects.length > 0 ? rects[0] : range.getBoundingClientRect?.();
  if (!rect || (rect.width === 0 && rect.height === 0 && rect.top === 0 && rect.bottom === 0)) return null;
  return { top: rect.top, bottom: rect.bottom, height: rect.height ?? rect.bottom - rect.top };
}

function collectTextNodes(block: HTMLElement): Text[] {
  const doc = block.ownerDocument;
  if (!doc || typeof doc.createTreeWalker !== "function") return [];
  const showText = typeof NodeFilter !== "undefined" ? NodeFilter.SHOW_TEXT : 4;
  const walker = doc.createTreeWalker(block, showText);
  const nodes: Text[] = [];
  let node = walker.nextNode();
  while (node) {
    nodes.push(node as Text);
    node = walker.nextNode();
  }
  return nodes;
}

function findFirstWholeLineLetter(block: HTMLElement, edge: number): number | null {
  const doc = block.ownerDocument;
  if (!doc || typeof doc.createRange !== "function") return 0;
  const textNodes = collectTextNodes(block);
  if (textNodes.length === 0) return null;
  let lettersSoFar = 0;
  let prevClippedBottom: number | null = null;
  for (const textNode of textNodes) {
    const text = textNode.data;
    const range = doc.createRange();
    range.selectNodeContents(textNode);
    const nodeRect = range.getBoundingClientRect?.();
    if (nodeRect && nodeRect.bottom <= edge) {
      lettersSoFar += lettersBefore(text, text.length);
      prevClippedBottom = null;
      continue;
    }
    const letterOffsets: number[] = [];
    for (let i = 0; i < text.length; i++) {
      if (!isTextPlaceLetter(text[i])) continue;
      if (i > 0) {
        const c = text.charCodeAt(i);
        const p = text.charCodeAt(i - 1);
        if (c >= 0xdc00 && c <= 0xdfff && p >= 0xd800 && p <= 0xdbff) continue;
      }
      letterOffsets.push(i);
    }
    if (letterOffsets.length === 0) continue;
    const minTop = prevClippedBottom != null ? Math.max(edge - 0.5, prevClippedBottom - 1) : edge - 0.5;
    const lastRect = charRectOf(textNode, letterOffsets[letterOffsets.length - 1]);
    if (lastRect && lastRect.top < minTop) {
      lettersSoFar += lettersBefore(text, text.length);
      prevClippedBottom = lastRect.bottom;
      continue;
    }
    let lo = 0;
    let hi = letterOffsets.length - 1;
    while (lo < hi) {
      const mid = (lo + hi) >>> 1;
      const r = charRectOf(textNode, letterOffsets[mid]);
      if (!r || r.top < minTop) lo = mid + 1;
      else hi = mid;
    }
    const found = charRectOf(textNode, letterOffsets[lo]);
    if (found && found.top >= minTop) {
      return lettersSoFar + lettersBefore(text, letterOffsets[lo]);
    }
    lettersSoFar += lettersBefore(text, text.length);
    prevClippedBottom = found ? found.bottom : null;
  }
  return null;
}

function isMeaningfulBlock(block: HTMLElement): boolean {
  return block.dataset?.blockKind !== "separator";
}

/**
 * Measures what sits at the constant top edge (`topEdgePx` below `container`'s top):
 * - `{ kind: "end" }` when `hasMoved` and the end of the chapter text is on screen.
 * - `{ kind: "start" }` when the title or first block top is at/below the edge.
 * - `{ kind: "text", ordinal, letter }` for the first whole line wholly below the edge.
 * - `{ kind: "image", ordinal, scrolledPast }` when an image crosses the edge.
 */
export function measureTopOfPage(
  container: HTMLElement,
  options?: { topEdgePx?: number; hasMoved?: boolean },
): TopOfPage {
  const topEdgePx = options?.topEdgePx ?? READER_TOP_EDGE_PX;
  const blocks = Array.from(container.querySelectorAll<HTMLElement>("[data-ordinal]"));
  if (blocks.length === 0) return { kind: "start" };
  const rawRect = container.getBoundingClientRect();
  const containerRect: BoxRect = {
    top: rawRect.top,
    bottom: rawRect.bottom,
    height: rawRect.height ?? rawRect.bottom - rawRect.top,
  };
  const edge = containerRect.top + topEdgePx;

  if (options?.hasMoved) {
    let lastMeaningful = blocks[blocks.length - 1];
    for (let i = blocks.length - 1; i >= 0; i--) {
      if (isMeaningfulBlock(blocks[i])) {
        lastMeaningful = blocks[i];
        break;
      }
    }
    const lastRect = blockRectOf(lastMeaningful, container, containerRect);
    if (
      lastRect.bottom <= containerRect.bottom + ROUNDING_PX ||
      container.scrollTop + container.clientHeight >= container.scrollHeight - ROUNDING_PX
    ) {
      return { kind: "end" };
    }
  }

  if (container.scrollTop <= 0) return { kind: "start" };
  const firstRect = blockRectOf(blocks[0], container, containerRect);
  if (firstRect.top >= edge - 0.5) return { kind: "start" };

  let lo = 0;
  let hi = blocks.length - 1;
  while (lo < hi) {
    const mid = (lo + hi) >>> 1;
    const r = blockRectOf(blocks[mid], container, containerRect);
    if (r.bottom <= edge) lo = mid + 1;
    else hi = mid;
  }

  for (let i = lo; i < blocks.length; i++) {
    const block = blocks[i];
    const kind = block.dataset?.blockKind ?? "text";
    const ordinal = Number(block.dataset?.ordinal ?? 0);
    if (kind === "separator") continue;
    if (kind === "image") {
      const target = (typeof block.querySelector === "function" ? block.querySelector<HTMLElement>("img") : null) ?? block;
      const imgRect = blockRectOf(target, container, containerRect);
      if (imgRect.bottom <= edge) continue;
      if (imgRect.top >= edge) return { kind: "image", ordinal, scrolledPast: 0 };
      const height = Math.max(1, imgRect.height);
      const scrolledPast = Math.max(0, Math.min(1, (edge - imgRect.top) / height));
      return { kind: "image", ordinal, scrolledPast };
    }
    const rect = blockRectOf(block, container, containerRect);
    if (rect.top >= edge - 0.5) return { kind: "text", ordinal, letter: 0 };
    const letter = findFirstWholeLineLetter(block, edge);
    if (letter != null) return { kind: "text", ordinal, letter };
  }

  const last = blocks[blocks.length - 1];
  return { kind: "text", ordinal: Number(last.dataset?.ordinal ?? 0), letter: 0 };
}

/** Computes the target `scrollTop` that puts `top` at `topEdgePx` below `container`'s top. */
export function scrollTopForTopOfPage(
  container: HTMLElement,
  top: TopOfPage,
  topEdgePx = READER_TOP_EDGE_PX,
): number | null {
  const maxScroll = Math.max(0, container.scrollHeight - container.clientHeight);
  if (top.kind === "start") return 0;
  if (top.kind === "end") return maxScroll;
  const block = container.querySelector<HTMLElement>(`[data-ordinal="${top.ordinal}"]`);
  if (!block) return null;
  const rawRect = container.getBoundingClientRect();
  const containerRect: BoxRect = {
    top: rawRect.top,
    bottom: rawRect.bottom,
    height: rawRect.height ?? rawRect.bottom - rawRect.top,
  };
  const edge = containerRect.top + topEdgePx;
  const clamp = (raw: number) => Math.max(0, Math.min(maxScroll, Math.floor(raw)));

  if (top.kind === "image") {
    const target = (typeof block.querySelector === "function" ? block.querySelector<HTMLElement>("img") : null) ?? block;
    const imgRect = blockRectOf(target, container, containerRect);
    const ratio = Number.isFinite(top.scrolledPast) ? Math.max(0, Math.min(1, top.scrolledPast)) : 0;
    const pointY = imgRect.top + imgRect.height * ratio;
    return clamp(container.scrollTop + (pointY - edge));
  }

  if (top.letter <= 0) {
    const rect = blockRectOf(block, container, containerRect);
    return clamp(container.scrollTop + (rect.top - edge));
  }

  const textNodes = collectTextNodes(block);
  let lettersSoFar = 0;
  let lastNode: Text | null = null;
  let lastNodeStart = 0;
  for (const textNode of textNodes) {
    const count = lettersBefore(textNode.data, textNode.data.length);
    if (count > 0) {
      lastNode = textNode;
      lastNodeStart = lettersSoFar;
      if (lettersSoFar + count > top.letter) {
        const offset = offsetOfLetter(textNode.data, top.letter - lettersSoFar);
        const charRect = charRectOf(textNode, offset);
        if (charRect) return clamp(container.scrollTop + (charRect.top - edge));
        break;
      }
    }
    lettersSoFar += count;
  }
  if (lastNode) {
    const offset = offsetOfLetter(lastNode.data, Math.max(0, top.letter - lastNodeStart));
    const charRect = charRectOf(lastNode, offset);
    if (charRect) return clamp(container.scrollTop + (charRect.top - edge));
  }
  const rect = blockRectOf(block, container, containerRect);
  return clamp(container.scrollTop + (rect.top - edge));
}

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
