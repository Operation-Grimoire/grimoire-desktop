import { currentLang, t } from "../i18n/runtime.ts";

/** One localized label per local midnight, even in a feed with thousands of chapters. */
export function createDayLabel(lang: string) {
  const today = new Date();
  today.setHours(0, 0, 0, 0);
  const yesterday = new Date(today);
  yesterday.setDate(today.getDate() - 1);
  const labels = new Map([
    [today.getTime(), t("common.today")],
    [yesterday.getTime(), t("common.yesterday")],
  ]);
  const format = new Intl.DateTimeFormat(lang, { month: "short", day: "numeric", year: "numeric" });
  return (millis: number) => {
    const day = new Date(millis).setHours(0, 0, 0, 0);
    let label = labels.get(day);
    if (label === undefined) {
      label = format.format(day);
      labels.set(day, label);
    }
    return label;
  };
}

/** "just now", "5 min ago", "3 h ago", else a short date, in the UI language. */
export function relativeTime(millis: number, now = Date.now()): string {
  const minutes = Math.round((now - millis) / 60_000);
  if (minutes < 1) return t("common.justNow");
  if (minutes < 60) return t("common.minutesAgo", { count: minutes });
  const hours = Math.round(minutes / 60);
  if (hours < 24) return t("common.hoursAgo", { count: hours });
  return new Date(millis).toLocaleDateString(currentLang(), { month: "short", day: "numeric" });
}
