import { useEffect, useState } from "react";
import { t } from "../i18n";

/**
 * Matches Android's rememberDelayedVisibility(200ms): prevents skeleton/loader flicker
 * on fast local SQLite reads while showing smooth placeholders on slower network fetches.
 */
export function useDelayedLoading(active: boolean, delayMs = 200): boolean {
  const [visible, setVisible] = useState(false);

  useEffect(() => {
    if (!active) {
      setVisible(false);
      return;
    }
    const id = window.setTimeout(() => setVisible(true), delayMs);
    return () => window.clearTimeout(id);
  }, [active, delayMs]);

  return visible;
}

export function CoverGridSkeleton({ count = 12 }: { count?: number }) {
  return (
    <div
      role="status"
      aria-busy="true"
      aria-label={t("controls.loadingTitles")}
      className="grid grid-cols-[repeat(auto-fill,minmax(146px,1fr))] gap-x-4 gap-y-6"
    >
      {Array.from({ length: count }).map((_, i) => (
        <div key={i} className="flex flex-col">
          <div className="aspect-[2/3] w-full rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)] animate-shimmer" />
          <div className="mt-2 h-3.5 w-4/5 rounded bg-[var(--bg-surface)] animate-shimmer" />
          <div className="mt-1.5 h-3 w-1/2 rounded bg-[var(--bg-surface)] animate-shimmer" />
        </div>
      ))}
    </div>
  );
}

export function ReaderSkeleton({ maxWidth }: { maxWidth: number }) {
  const widths = ["92%", "98%", "86%", "95%", "74%", "96%", "90%", "65%", "94%", "88%"];
  return (
    <div
      role="status"
      aria-busy="true"
      aria-label={t("controls.loadingChapter")}
      className="mx-auto flex flex-col gap-4 pt-4"
      style={{ maxWidth }}
    >
      <div className="mb-4 h-8 w-2/3 rounded-lg bg-current/10 animate-shimmer" />
      {widths.map((w, i) => (
        <div
          key={i}
          className="h-4 rounded bg-current/10 animate-shimmer"
          style={{ width: w }}
        />
      ))}
    </div>
  );
}
