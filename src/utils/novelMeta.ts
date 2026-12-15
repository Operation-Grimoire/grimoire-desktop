/** "On hiatus" for ON_HIATUS; null for a missing or unknown status, which is not worth a label. */
export function novelStatusLabel(status: string | null | undefined): string | null {
  const text = (status ?? "").trim().replace(/_+/g, " ").toLowerCase();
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
