/**
 * Layout of the shareable novel card, after Android's NovelShareCard: a portrait card whose colours come
 * from the cover. Everything here is pure, so it can be tested without a canvas; shareCardCanvas.ts draws it.
 */
import { currentLang, t } from "../i18n/runtime.ts";

export const CARD_WIDTH = 1080;
export const CARD_HEIGHT = 1620;

const MARGIN = 80;
const TEXT_WIDTH = CARD_WIDTH - MARGIN * 2;
const COVER_TOP = 80;
const COVER_MAX_WIDTH = 640;
const COVER_MIN_HEIGHT = 420;
const COVER_GAP = 48;
/** Space kept between the text under the cover and the block fixed to the bottom. */
const BLOCK_GAP = 32;
/** The statistics sit above the wordmark. */
const BOTTOM_INSET = 132;

export interface ShareCardProgress {
  read: number;
  total: number;
  percent: number;
}

export interface ShareCardData {
  title: string;
  author: string | null;
  source: string | null;
  status: string | null;
  genres: string[];
  synopsis: string | null;
  /** The user's own 1 to 10 rating. */
  rating: number | null;
  progress: ShareCardProgress | null;
}

export interface ShareCardOptions {
  synopsis: boolean;
  rating: boolean;
  progress: boolean;
}

/** Drops what the user switched off. */
export function applyShareOptions(data: ShareCardData, options: ShareCardOptions): ShareCardData {
  return {
    ...data,
    synopsis: options.synopsis ? data.synopsis : null,
    rating: options.rating ? data.rating : null,
    progress: options.progress ? data.progress : null,
  };
}

/** Locked chapters cannot be read, so they are not counted. 100% means every chapter was read. */
export function shareProgress(read: number, total: number, locked: number): ShareCardProgress | null {
  const readable = Math.max(0, total - locked);
  if (readable === 0) return null;
  const done = Math.min(Math.max(0, read), readable);
  return { read: done, total: readable, percent: Math.floor((done / readable) * 100) };
}

export function shareCardFileName(title: string): string {
  const name = title
    .replace(/[<>:"/\\|?*\u0000-\u001f]/g, "")
    .replace(/\s+/g, " ")
    .trim();
  // Windows refuses names that end in a dot.
  return `${splitGraphemes(name).slice(0, 80).join("").replace(/[. ]+$/, "") || "Grimoire novel"}.png`;
}

const segmenter = new Intl.Segmenter(undefined, { granularity: "grapheme" });
const splitGraphemes = (text: string) => Array.from(segmenter.segment(text), (s) => s.segment);

type Measure = (text: string) => number;

/** Shortens text to the width with an ellipsis, never splitting an emoji or accented letter. */
export function ellipsize(text: string, maxWidth: number, measure: Measure, force = false): string {
  if (!force && measure(text) <= maxWidth) return text;
  const parts = splitGraphemes(text);
  let low = 0;
  let high = parts.length;
  while (low < high) {
    const mid = Math.ceil((low + high) / 2);
    if (measure(`${parts.slice(0, mid).join("").trimEnd()}…`) <= maxWidth) low = mid;
    else high = mid - 1;
  }
  return `${parts.slice(0, low).join("").trimEnd()}…`;
}

// Chinese and Japanese break between any two characters, but closing punctuation stays with the one before it.
const CJK = "\\u3005-\\u3007\\u3040-\\u30ff\\u3400-\\u4dbf\\u4e00-\\u9fff\\uf900-\\ufaff";
const CLOSING = "\\u3001\\u3002\\u300d\\u300f\\u3011\\u3015\\uff01\\uff09\\uff0c\\uff0e\\uff1a\\uff1b\\uff1f\\u2026";
const TOKENS = new RegExp(`\\s+|[${CJK}][${CLOSING}]*|[^\\s${CJK}]+`, "g");

/** Greedy line breaking; a word wider than the line is split, and text past maxLines ends in an ellipsis. */
export function wrapText(text: string, maxWidth: number, maxLines: number, measure: Measure): string[] {
  const clean = text.replace(/\s+/g, " ").trim();
  if (!clean || maxLines < 1) return [];
  const lines: string[] = [];
  let line = "";
  // Where the current line starts, so the last one can be shortened from everything that is left.
  let start = 0;
  let at = 0;
  const finish = (next: number) => {
    lines.push(line.trimEnd());
    line = "";
    start = next;
  };
  for (const token of clean.match(TOKENS) ?? []) {
    const pieces = !token.trim() || measure(token) <= maxWidth ? [token] : splitGraphemes(token);
    // A split word starts on its own line only when nothing of it would fit on this one.
    for (const piece of pieces) {
      if (line && piece.trim() && measure(line + piece) > maxWidth) {
        if (lines.length === maxLines - 1) return [...lines, ellipsize(clean.slice(start), maxWidth, measure, true)];
        finish(at);
      }
      if (line || piece.trim()) line += piece;
      at += piece.length;
    }
  }
  if (line.trim()) finish(at);
  return lines;
}

/** As many whole genres as fit on one line. */
export function fitGenres(genres: readonly string[], maxWidth: number, measure: Measure): string {
  let line = "";
  for (const genre of genres) {
    const next = line ? `${line} · ${genre}` : genre;
    if (measure(next) > maxWidth) break;
    line = next;
  }
  return line || (genres.length > 0 ? ellipsize(genres[0], maxWidth, measure) : "");
}

export interface Rect {
  x: number;
  y: number;
  width: number;
  height: number;
}

export interface TextStyle {
  size: number;
  weight: number;
  lineHeight: number;
}

const STYLES = {
  title: { size: 58, weight: 700, lineHeight: 70 },
  author: { size: 38, weight: 400, lineHeight: 48 },
  meta: { size: 32, weight: 500, lineHeight: 42 },
  genres: { size: 30, weight: 400, lineHeight: 40 },
  synopsis: { size: 32, weight: 400, lineHeight: 46 },
} satisfies Record<string, TextStyle>;

export type TextRole = keyof typeof STYLES;

export interface TextBlock {
  role: TextRole;
  style: TextStyle;
  x: number;
  y: number;
  lines: string[];
}

export interface ShareCardLayout {
  cover: Rect;
  text: TextBlock[];
  /** Top of the large percentage and rating; null when neither is shown. */
  numbersTop: number | null;
  rating: { value: string; align: "left" | "right" } | null;
  progress: { percent: string; bar: Rect; fill: number; label: string; labelTop: number } | null;
  left: number;
  right: number;
  wordmarkBaseline: number;
}

const NUMBER_SIZE = 130;
const BAR_HEIGHT = 22;
const STAT_HEIGHT = 48;

/**
 * The numbers are fixed to the bottom and the text is measured first; the cover takes the space that is
 * left. So a long title or a synopsis makes the cover smaller and can never run into the numbers.
 */
export function layoutShareCard(
  data: ShareCardData,
  coverAspect: number,
  measure: (text: string, style: TextStyle) => number,
): ShareCardLayout {
  const bottom = CARD_HEIGHT - BOTTOM_INSET;
  const labelTop = bottom - STAT_HEIGHT;
  const barTop = labelTop - 24 - BAR_HEIGHT;
  const numbersTop = data.progress
    ? barTop - 16 - NUMBER_SIZE
    : data.rating != null
      ? bottom - NUMBER_SIZE
      : null;
  const limit = (numbersTop ?? bottom) - BLOCK_GAP;

  const blocks: { role: TextRole; gap: number; lines: string[] }[] = [];
  const add = (role: TextRole, gap: number, lines: string[]) => {
    if (lines.length > 0) blocks.push({ role, gap: blocks.length > 0 ? gap : 0, lines });
  };
  const measured = (role: TextRole) => (text: string) => measure(text, STYLES[role]);
  add("title", 0, wrapText(data.title || t("share.untitled"), TEXT_WIDTH, 2, measured("title")));
  if (data.author?.trim()) add("author", 10, wrapText(`by ${data.author}`, TEXT_WIDTH, 1, measured("author")));
  const meta = [data.source, data.status].filter((part) => part?.trim()).join(" · ");
  if (meta) add("meta", 12, wrapText(meta, TEXT_WIDTH, 1, measured("meta")));
  const genres = fitGenres(data.genres, TEXT_WIDTH, measured("genres"));
  if (genres) add("genres", 4, [genres]);
  if (data.synopsis) add("synopsis", 22, wrapText(data.synopsis, TEXT_WIDTH, data.progress ? 4 : 6, measured("synopsis")));

  const textHeight = blocks.reduce((sum, b) => sum + b.gap + b.lines.length * STYLES[b.role].lineHeight, 0);
  const aspect = Math.min(1.5, Math.max(1.2, coverAspect || 1.5));
  const room = Math.max(COVER_MIN_HEIGHT, limit - COVER_TOP - COVER_GAP - textHeight);
  const coverWidth = Math.floor(Math.min(COVER_MAX_WIDTH, room / aspect));
  const coverHeight = Math.floor(coverWidth * aspect);
  // With little text the widest cover does not fill the space; centre what there is.
  const coverTop = COVER_TOP + Math.floor((room - coverHeight) / 2);

  let y = coverTop + coverHeight + COVER_GAP;
  const text = blocks.map(({ role, gap, lines }): TextBlock => {
    const block = { role, style: STYLES[role], x: MARGIN, y: y + gap, lines };
    y = block.y + lines.length * STYLES[role].lineHeight;
    return block;
  });

  return {
    cover: { x: (CARD_WIDTH - coverWidth) / 2, y: coverTop, width: coverWidth, height: coverHeight },
    text,
    numbersTop,
    rating: data.rating != null ? { value: String(data.rating), align: data.progress ? "right" : "left" } : null,
    progress: data.progress && {
      percent: `${data.progress.percent}%`,
      bar: { x: MARGIN, y: barTop, width: TEXT_WIDTH, height: BAR_HEIGHT },
      // A started novel shows at least a round dot.
      fill: data.progress.read > 0 ? Math.max(BAR_HEIGHT, (TEXT_WIDTH * data.progress.percent) / 100) : 0,
      label: t("share.chapters", {
        read: data.progress.read.toLocaleString(currentLang()),
        total: data.progress.total.toLocaleString(currentLang()),
      }),

      labelTop,
    },
    left: MARGIN,
    right: CARD_WIDTH - MARGIN,
    wordmarkBaseline: CARD_HEIGHT - 72,
  };
}

export type Rgb = [number, number, number];

export interface CardPalette {
  top: Rgb;
  bottom: Rgb;
  accent: Rgb;
}

export const DEFAULT_PALETTE: CardPalette = { top: [38, 42, 58], bottom: [18, 20, 30], accent: [120, 150, 255] };

const saturation = ([r, g, b]: Rgb) => {
  const max = Math.max(r, g, b);
  return max === 0 ? 0 : (max - Math.min(r, g, b)) / max;
};
const luminance = ([r, g, b]: Rgb) => (0.299 * r + 0.587 * g + 0.114 * b) / 255;
const mix = (a: Rgb, b: Rgb, t: number) => a.map((v, i) => Math.round(v * (1 - t) + b[i] * t)) as Rgb;

/** Lightens a colour until it stands out on the dark background. */
function readable(color: Rgb): Rgb {
  const light = luminance(color);
  return light >= 0.5 ? color : mix(color, [255, 255, 255], (0.5 - light) / (1 - light));
}

/**
 * Android's colour extraction: groups RGBA pixels into coarse buckets, takes the most common coloured one
 * for the background and the most saturated common one for the accent. The background is always darkened
 * enough for white text.
 */
export function extractPalette(pixels: ArrayLike<number>): CardPalette {
  const buckets = new Map<number, { count: number; sum: Rgb }>();
  for (let i = 0; i + 3 < pixels.length; i += 4) {
    if (pixels[i + 3] < 128) continue;
    const [r, g, b] = [pixels[i], pixels[i + 1], pixels[i + 2]];
    const key = ((r >> 4) << 8) | ((g >> 4) << 4) | (b >> 4);
    const bucket = buckets.get(key) ?? { count: 0, sum: [0, 0, 0] };
    bucket.count++;
    bucket.sum[0] += r;
    bucket.sum[1] += g;
    bucket.sum[2] += b;
    buckets.set(key, bucket);
  }
  if (buckets.size === 0) return DEFAULT_PALETTE;
  const colors = [...buckets.values()].map(({ count, sum }) => ({
    count,
    color: sum.map((v) => Math.round(v / count)) as Rgb,
  }));
  type Swatch = (typeof colors)[number];
  const best = (list: Swatch[], score: (s: Swatch) => number) =>
    list.reduce<Swatch | null>((top, s) => (top === null || score(s) > score(top) ? s : top), null);

  // Near-white and near-black page backgrounds and borders would hide the artwork's colour.
  const colorful = colors.filter(({ color }) => {
    const light = luminance(color);
    return saturation(color) > 0.15 && light >= 0.12 && light <= 0.9;
  });
  const base = (best(colorful, (s) => s.count * (0.5 + saturation(s.color))) ?? best(colors, (s) => s.count)!).color;
  const total = colors.reduce((sum, s) => sum + s.count, 0);
  // Dark artwork is often very saturated, so it is only used when the cover has nothing else.
  const common = (colorful.length > 0 ? colorful : colors).filter((s) => s.count >= Math.max(2, Math.floor(total * 0.02)));
  const vivid = best(common, (s) => saturation(s.color) * Math.sqrt(s.count))?.color ?? base;
  return {
    top: mix(base, [0, 0, 0], 0.42),
    bottom: mix(base, [0, 0, 0], 0.74),
    accent: readable(saturation(vivid) < 0.3 ? mix(base, [255, 255, 255], 0.4) : mix(vivid, [255, 255, 255], 0.15)),
  };
}
