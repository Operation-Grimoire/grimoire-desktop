import { currentLang } from "../i18n/runtime.ts";

const countFormats = new Map<string, Intl.NumberFormat>();

/** A quantity in the UI language's digits and grouping, as `{count}` in messages shows it: 1,234. */
export function formatCount(value: number, lang = currentLang()): string {
  let format = countFormats.get(lang);
  if (!format) {
    format = new Intl.NumberFormat(lang);
    countFormats.set(lang, format);
  }
  return format.format(value);
}

/** A chapter's own number, never grouped: 1187, 12.5. */
export function formatChapterNumber(value: number, lang = currentLang()): string {
  return new Intl.NumberFormat(lang, { maximumFractionDigits: 2, useGrouping: false }).format(value);
}

/** Done of total, such as 7/1,018. Done comes first in right-to-left languages too: show it in a `<bdi dir="ltr">`. */
export function formatProgress(done: number, total: number, lang = currentLang()): string {
  return `${formatCount(done, lang)}/${formatCount(total, lang)}`;
}

/** Percent read, rounded down so 100% only shows once nothing is left. */
export function percentRead(read: number, total: number): number {
  return total > 0 ? Math.max(0, Math.min(100, Math.floor((read / total) * 100))) : 0;
}

/** A whole percent in the UI language's digits: 42%. */
export function formatPercent(percent: number, lang = currentLang()): string {
  return new Intl.NumberFormat(lang, { style: "percent" }).format(percent / 100);
}

/** A date with its time, without seconds, in the UI language. */
export function formatDateTime(millis: number, lang = currentLang()): string {
  return new Date(millis).toLocaleString(lang, { dateStyle: "medium", timeStyle: "short" });
}

/** A time of day, without seconds, in the UI language. */
export function formatTime(millis: number, lang = currentLang()): string {
  return new Date(millis).toLocaleTimeString(lang, { timeStyle: "short" });
}

/** Text that always reads left to right, such as a version, for use inside a translated sentence. */
export function isolateLtr(text: string): string {
  return `\u2066${text}\u2069`;
}
