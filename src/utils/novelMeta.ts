import type { MessageKey } from "../i18n/en.ts";
import { t } from "../i18n/runtime.ts";

const STATUS_KEYS: Readonly<Record<string, MessageKey>> = {
  ONGOING: "status.ongoing",
  COMPLETED: "status.completed",
  ON_HIATUS: "status.onHiatus",
  HIATUS: "status.onHiatus",
  CANCELLED: "status.cancelled",
};

/**
 * "On hiatus" for ON_HIATUS, in the active language; null for a missing or unknown status, which is
 * not worth a label. A status we have no translation for is shown as the source wrote it.
 */
export function novelStatusLabel(status: string | null | undefined): string | null {
  const raw = (status ?? "").trim();
  const key = STATUS_KEYS[raw.toUpperCase()];
  if (key) return t(key);
  const text = raw.replace(/_+/g, " ").toLowerCase();
  if (!text || text === "unknown") return null;
  return text[0].toUpperCase() + text.slice(1);
}

/** Sources often repeat genres, sometimes with different casing. */
export function uniqueGenres(genres: readonly string[]): string[] {
  const seen = new Set<string>();
  return genres
    .map((g) => g.trim())
    .filter((g) => {
      const key = g.toLowerCase();
      if (!g || seen.has(key)) return false;
      seen.add(key);
      return true;
    });
}
