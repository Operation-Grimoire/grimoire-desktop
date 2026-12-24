import { currentLang, t } from "../i18n/runtime.ts";

/** "Today", "Yesterday", else a short date, in the UI language. `today` and `yesterday` are local midnights. */
export function dayLabel(millis: number, today: number, yesterday: number): string {
  const d = new Date(millis);
  d.setHours(0, 0, 0, 0);
  if (d.getTime() === today) return t("common.today");
  if (d.getTime() === yesterday) return t("common.yesterday");
  return d.toLocaleDateString(currentLang(), { month: "short", day: "numeric", year: "numeric" });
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
