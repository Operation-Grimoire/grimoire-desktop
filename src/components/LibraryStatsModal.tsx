import { useMemo, type ReactNode } from "react";
import type { ReaderState } from "../api/types";
import { ModalDialog } from "./ModalDialog";
import { percentRead } from "../utils/format";
import { totalOf } from "../utils/libraryFilters";
import { useI18n, type MessageKey } from "../i18n";

const STATUS_LABELS: Record<string, MessageKey> = {
  ONGOING: "status.ongoing",
  COMPLETED: "status.completed",
  ON_HIATUS: "status.onHiatus",
  CANCELLED: "status.cancelled",
  UNKNOWN: "status.unknown",
};

export function LibraryStatsModal({
  state,
  includeLockedInTotals,
  onClose,
}: {
  state: ReaderState;
  /** The Library's "Locked chapters in totals" choice, so its totals and these agree. */
  includeLockedInTotals: boolean;
  onClose: () => void;
}) {
  const { t, lang } = useI18n();
  const stats = useMemo(() => {
    const books = state.library;
    let readableChapters = 0;
    let readChapters = 0;
    let downloadedChapters = 0;
    let ratingSum = 0;
    let ratedCount = 0;

    const statusCounts = new Map<string, number>();
    const genreCounts = new Map<string, { label: string; count: number }>();
    const sourceCounts = new Map<string, number>();

    const sourceNames = new Map<string, string>();
    if (state.knownSourceNames) {
      for (const [id, name] of Object.entries(state.knownSourceNames)) {
        sourceNames.set(id, name);
      }
    }
    for (const s of state.sources) {
      sourceNames.set(s.sourceId, s.name);
    }
    sourceNames.set("0", t("stats.localBooks"));

    for (const b of books) {
      const readable = totalOf(b, includeLockedInTotals);
      readableChapters += readable;
      readChapters += b.readCount;
      downloadedChapters += b.downloadedCount;
      if (b.userRating != null) {
        ratingSum += b.userRating;
        ratedCount++;
      }
      const st = b.novel.status || "UNKNOWN";
      statusCounts.set(st, (statusCounts.get(st) ?? 0) + 1);

      const sName = sourceNames.get(b.sourceId) ?? t("stats.sourceFallback", { id: b.sourceId.slice(0, 6) });
      sourceCounts.set(sName, (sourceCounts.get(sName) ?? 0) + 1);

      const seenGenres = new Set<string>();
      for (const raw of b.novel.genres) {
        const g = raw.trim();
        const k = g.toLowerCase();
        if (!g || seenGenres.has(k)) continue;
        seenGenres.add(k);
        const existing = genreCounts.get(k);
        if (existing) {
          existing.count += 1;
        } else {
          genreCounts.set(k, { label: g, count: 1 });
        }
      }
    }

    const completionPct =
      readableChapters > 0 ? percentRead(readChapters, readableChapters) : 0;
    const avgRating = ratedCount > 0 ? (ratingSum / ratedCount).toFixed(1) : null;

    const topGenres = Array.from(genreCounts.values())
      .sort((a, b) => b.count - a.count || a.label.localeCompare(b.label))
      .slice(0, 6)
      .map((entry) => [entry.label, entry.count] as const);
    const sortedSources = Array.from(sourceCounts.entries()).sort(
      (a, b) => b[1] - a[1] || a[0].localeCompare(b[0]),
    );
    const bySource = sortedSources.slice(0, 6);
    const extraSourceCount = Math.max(0, sortedSources.length - bySource.length);
    const byStatus = Array.from(statusCounts.entries()).sort((a, b) => b[1] - a[1]);

    return {
      totalBooks: books.length,
      readableChapters,
      readChapters,
      downloadedChapters,
      completionPct,
      avgRating,
      topGenres,
      bySource,
      extraSourceCount,
      byStatus,
    };
  }, [state.library, state.sources, state.knownSourceNames, includeLockedInTotals, t]);

  const number = (value: number) => value.toLocaleString(lang);
  return (
    <ModalDialog title={t("stats.title")} onClose={onClose} widthClass="w-[560px] max-w-[calc(100vw-32px)]">
      <div className="flex flex-col gap-6">
        <StatList
          rows={[
            [t("stats.novels"), number(stats.totalBooks)],
            [
              t("stats.chaptersRead"),
              `${number(stats.readChapters)} ${t("stats.ofTotal", { total: number(stats.readableChapters), percent: stats.completionPct })}`,
            ],
            [t("library.filterDownloaded"), number(stats.downloadedChapters)],
            ...(stats.avgRating
              ? [[t("stats.avgRating"), t("stats.ratingValue", { rating: stats.avgRating })] as [string, string]]
              : []),
          ]}
        />
        <div className="grid grid-cols-1 gap-6 sm:grid-cols-2">
          <StatList
            title={t("library.status")}
            rows={stats.byStatus.map(([status, count]) => [t(STATUS_LABELS[status] ?? "status.unknown"), number(count)])}
          />
          <StatList
            title={t("stats.sources")}
            rows={stats.bySource.map(([name, count]) => [name, number(count)])}
            more={stats.extraSourceCount > 0 && t("stats.moreSources", { count: stats.extraSourceCount })}
          />
          {stats.topGenres.length > 0 && (
            <StatList
              title={t("stats.topGenres")}
              rows={stats.topGenres.map(([genre, count]) => [genre, number(count)])}
            />
          )}
        </div>
      </div>
    </ModalDialog>
  );
}

function StatList({ title, rows, more }: { title?: string; rows: [string, string][]; more?: ReactNode }) {
  return (
    <section>
      {title && <h3 className="mb-1 text-body font-semibold">{title}</h3>}
      <dl className="text-body">
        {rows.map(([label, value]) => (
          <div key={label} className="flex items-baseline justify-between gap-3 py-0.5">
            <dt className="truncate text-muted-foreground">{label}</dt>
            <dd className="shrink-0 tabular-nums">{value}</dd>
          </div>
        ))}
      </dl>
      {more && <p className="py-0.5 text-body text-faint">{more}</p>}
    </section>
  );
}
