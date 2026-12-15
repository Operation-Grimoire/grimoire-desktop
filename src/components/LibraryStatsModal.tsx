import { useMemo } from "react";
import { BookOpen, CheckCircle2, Download, Library, Star } from "lucide-react";
import type { ReaderState } from "../api/types";
import { ModalDialog } from "./ModalDialog";
import { totalOf } from "../utils/libraryFilters";

const STATUS_META: Record<string, { label: string; color: string }> = {
  ONGOING: { label: "Ongoing", color: "var(--accent)" },
  COMPLETED: { label: "Completed", color: "#22c55e" },
  ON_HIATUS: { label: "On hiatus", color: "var(--warn)" },
  CANCELLED: { label: "Cancelled", color: "var(--danger)" },
  UNKNOWN: { label: "Unknown", color: "var(--text-muted)" },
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
  const stats = useMemo(() => {
    const books = state.library;
    let totalChapters = 0;
    let readableChapters = 0;
    let readChapters = 0;
    let downloadedChapters = 0;
    let completedBooks = 0;
    let ratingSum = 0;
    let ratedCount = 0;

    const statusCounts = new Map<string, number>();
    const genreCounts = new Map<string, { label: string; count: number }>();
    const sourceCounts = new Map<string, number>();

    const sourceNames = new Map<string, string>();
    sourceNames.set("0", "Local books");
    for (const s of state.sources) {
      sourceNames.set(s.sourceId, s.name);
    }

    for (const b of books) {
      totalChapters += b.totalChapters;
      const readable = totalOf(b, includeLockedInTotals);
      readableChapters += readable;
      readChapters += b.readCount;
      downloadedChapters += b.downloadedCount;
      if (readable > 0 && b.readCount >= readable) completedBooks++;
      if (b.userRating != null) {
        ratingSum += b.userRating;
        ratedCount++;
      }
      const st = b.novel.status || "UNKNOWN";
      statusCounts.set(st, (statusCounts.get(st) ?? 0) + 1);

      const sName = sourceNames.get(b.sourceId) ?? `Source ${b.sourceId.slice(0, 6)}`;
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
      readableChapters > 0 ? Math.min(100, Math.round((readChapters / readableChapters) * 100)) : 0;
    const avgRating = ratedCount > 0 ? (ratingSum / ratedCount).toFixed(1) : null;

    const topGenres = Array.from(genreCounts.values())
      .sort((a, b) => b.count - a.count || a.label.localeCompare(b.label))
      .slice(0, 10)
      .map((entry) => [entry.label, entry.count] as const);
    const sortedSources = Array.from(sourceCounts.entries()).sort(
      (a, b) => b[1] - a[1] || a[0].localeCompare(b[0]),
    );
    const bySource = sortedSources.slice(0, 8);
    const extraSourceCount = Math.max(0, sortedSources.length - bySource.length);
    const byStatus = Array.from(statusCounts.entries()).sort((a, b) => b[1] - a[1]);

    return {
      totalBooks: books.length,
      completedBooks,
      totalChapters,
      readableChapters,
      readChapters,
      downloadedChapters,
      completionPct,
      avgRating,
      ratedCount,
      topGenres,
      bySource,
      extraSourceCount,
      byStatus,
    };
  }, [state.library, state.sources, includeLockedInTotals]);

  return (
    <ModalDialog
      title="Library statistics"
      onClose={onClose}
      widthClass="w-[560px] max-w-[calc(100vw-32px)]"
    >
      <div className="flex flex-col gap-5">
        {/* Top KPI grid */}
        <div className="grid grid-cols-2 gap-2.5 sm:grid-cols-4">
          <StatCard
            icon={Library}
            label="Novels"
            value={stats.totalBooks.toLocaleString()}
            sub={`${stats.completedBooks} caught up`}
          />
          <StatCard
            icon={BookOpen}
            label="Chapters read"
            value={stats.readChapters.toLocaleString()}
            sub={`of ${stats.readableChapters.toLocaleString()} (${stats.completionPct}%)`}
          />
          <StatCard
            icon={Download}
            label="Saved offline"
            value={stats.downloadedChapters.toLocaleString()}
            sub={
              stats.totalChapters > 0
                ? `${Math.round((stats.downloadedChapters / stats.totalChapters) * 100)}% of chapters`
                : "0%"
            }
          />
          <StatCard
            icon={Star}
            label="Avg rating"
            value={stats.avgRating ? `${stats.avgRating}/10` : "—"}
            sub={stats.ratedCount > 0 ? `${stats.ratedCount} rated` : "No ratings yet"}
          />
        </div>

        {/* Reading completion progress bar */}
        {stats.readableChapters > 0 && (
          <section className="rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/55 p-3.5">
            <div className="flex items-center justify-between text-[12px]">
              <span className="inline-flex items-center gap-1.5 font-medium text-[var(--text-primary)]">
                <CheckCircle2 className="h-3.5 w-3.5 text-[var(--accent)]" />
                Overall reading progress
              </span>
              <span className="font-semibold tabular-nums text-[var(--accent)]">
                {stats.completionPct}%
              </span>
            </div>
            <div className="mt-2 h-2 w-full overflow-hidden rounded-full bg-[var(--bg-elevated)]">
              <div
                className="h-full rounded-full bg-[var(--accent)] transition-[width] duration-300"
                style={{ width: `${stats.completionPct}%` }}
              />
            </div>
          </section>
        )}

        {/* Status breakdown */}
        {stats.byStatus.length > 0 && (
          <section>
            <h4 className="mb-2 text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
              By publication status
            </h4>
            <div className="flex h-2.5 w-full overflow-hidden rounded-full bg-[var(--bg-surface)]">
              {stats.byStatus.map(([status, count]) => {
                const meta = STATUS_META[status] ?? STATUS_META.UNKNOWN;
                const pct = (count / stats.totalBooks) * 100;
                return (
                  <div
                    key={status}
                    title={`${meta.label}: ${count}`}
                    style={{ width: `${pct}%`, backgroundColor: meta.color }}
                    className="h-full first:rounded-l-full last:rounded-r-full"
                  />
                );
              })}
            </div>
            <div className="mt-2.5 flex flex-wrap gap-x-4 gap-y-1.5 text-[12px]">
              {stats.byStatus.map(([status, count]) => {
                const meta = STATUS_META[status] ?? STATUS_META.UNKNOWN;
                return (
                  <span key={status} className="inline-flex items-center gap-1.5 text-[var(--text-secondary)]">
                    <span
                      className="h-2 w-2 rounded-full"
                      style={{ backgroundColor: meta.color }}
                    />
                    <span>{meta.label}</span>
                    <span className="font-medium tabular-nums text-[var(--text-primary)]">{count}</span>
                  </span>
                );
              })}
            </div>
          </section>
        )}

        {/* By source */}
        {stats.bySource.length > 0 && (
          <section>
            <h4 className="mb-2 text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
              Sources
            </h4>
            <div className="divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/45">
              {stats.bySource.map(([name, count]) => (
                <div key={name} className="flex items-center justify-between gap-3 px-3.5 py-2 text-[12.5px]">
                  <span className="truncate text-[var(--text-primary)]">{name}</span>
                  <span className="shrink-0 tabular-nums text-[var(--text-secondary)]">
                    {count} {count === 1 ? "novel" : "novels"}
                  </span>
                </div>
              ))}
              {stats.extraSourceCount > 0 && (
                <div className="px-3.5 py-2 text-[12px] text-[var(--text-muted)]">
                  +{stats.extraSourceCount} more {stats.extraSourceCount === 1 ? "source" : "sources"}
                </div>
              )}
            </div>
          </section>
        )}

        {/* Top genres */}
        {stats.topGenres.length > 0 && (
          <section>
            <h4 className="mb-2 text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
              Top genres
            </h4>
            <div className="flex flex-wrap gap-1.5">
              {stats.topGenres.map(([genre, count]) => (
                <span
                  key={genre}
                  className="inline-flex items-center gap-1.5 rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11.5px] text-[var(--text-secondary)]"
                >
                  <span>{genre}</span>
                  <span className="font-semibold tabular-nums text-[var(--text-primary)]">{count}</span>
                </span>
              ))}
            </div>
          </section>
        )}
      </div>
    </ModalDialog>
  );
}

function StatCard({
  icon: Icon,
  label,
  value,
  sub,
}: {
  icon: typeof Library;
  label: string;
  value: string;
  sub: string;
}) {
  return (
    <div className="rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/60 p-3">
      <div className="flex items-center gap-1.5 text-[11px] font-medium text-[var(--text-muted)]">
        <Icon className="h-3.5 w-3.5 text-[var(--accent)]" />
        <span>{label}</span>
      </div>
      <div className="mt-1.5 text-[18px] font-semibold tracking-[-0.02em] tabular-nums text-[var(--text-primary)]">
        {value}
      </div>
      <div className="mt-0.5 truncate text-[11px] text-[var(--text-secondary)]">{sub}</div>
    </div>
  );
}
