import type { Chapter } from "../api/types";
import { shownPercent } from "./readerProgress.ts";

/** Height of one chapter row in the novel page's list. Every row is one line, so the list never measures them. */
export const CHAPTER_ROW_HEIGHT = 44;

/**
 * The number beside each chapter, in reading order, whatever order the list is shown in: the source's own number
 * (12.5 included), or null for a chapter it left unnumbered, such as an author's note. A source that numbers nothing
 * gets positions instead, which is also what Jump to chapter number falls back to.
 */
export function chapterNumbers(chapters: readonly Pick<Chapter, "chapterNumber">[]): (number | null)[] {
  const numbered = chapters.some((c) => c.chapterNumber > 0);
  return chapters.map((c, i) => (!numbered ? i + 1 : c.chapterNumber >= 0 ? c.chapterNumber : null));
}

const CHAPTER_WORD =
  "chapter|chap|ch|chapitre|capítulo|capitulo|capitolo|cap|kapitel|rozdział|розділ|глава|chương|bölüm|bab";
const NUMBERED_TITLE = new RegExp(`^(${CHAPTER_WORD})?\\.?\\s*(\\d+(?:\\.\\d+)?)(：\\s*|\\s*[:.–—-]\\s+|\\s+)(.+)$`, "iu");

/**
 * A chapter's name without the number already shown beside it: "Chapter 12: The Gate" is "The Gate" next to 12.
 * Anything else in the name stays, and so does the whole name when the numbers differ or nothing else is left.
 */
export function chapterTitle(name: string, number: number | null): string {
  const match = number == null ? null : NUMBERED_TITLE.exec(name.trim());
  if (!match) return name;
  const [, word, written, separator, rest] = match;
  // "Chapter 12 The Gate" reads as a number and a title; "3 Kings" and "Chapter 12 (2)" do not.
  if (!separator.trim() && !(word && /^\p{L}/u.test(rest))) return name;
  // Numbers cross the bridge as 32-bit floats, so 12.1 arrives as 12.100000381.
  return Math.abs(Number(written) - number!) < 1e-3 ? rest : name;
}

/** The number to show beside a chapter named on its own, such as "Fury": null when its name already has it. */
export function missingNumber(name: string, number: number | null | undefined): number | null {
  if (number == null || number <= 0) return null;
  const written = name.match(/\d+(?:\.\d+)?/g) ?? [];
  return written.some((n) => Math.abs(Number(n) - number) < 1e-3) ? null : number;
}

/** Whether a chapter answers a search: by a part of its name, or by the start of the number beside it. */
export function matchesChapter(name: string, number: number | null, query: string): boolean {
  const q = query.trim().toLowerCase();
  if (name.toLowerCase().includes(q)) return true;
  // Typed on an Arabic keyboard, the same number has its own digits.
  const digits = q.replace(/[٠-٩]/g, (d) => String(d.charCodeAt(0) - 0x660));
  return number != null && /^\d/.test(digits) && String(Number(number.toFixed(2))).startsWith(digits);
}

/** How far into an unfinished chapter the reader is, as a whole percentage, or null when there is nothing to show. */
export function chapterPercent(chapter: Pick<Chapter, "read" | "locked" | "progress">): number | null {
  if (chapter.read || chapter.locked || chapter.progress == null) return null;
  const percent = shownPercent(false, chapter.progress);
  return percent > 0 && percent < 100 ? percent : null;
}
