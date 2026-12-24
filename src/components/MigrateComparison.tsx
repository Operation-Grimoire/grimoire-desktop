import { useId, useMemo, type ReactNode } from "react";
import { TriangleAlert } from "lucide-react";
import type { MigrationState, SavedBook } from "../api/types";
import { coverUrl } from "../api/client";
import type { MigrationMatch } from "../utils/migration";
import { formatCount } from "../utils/format";
import { useI18n } from "../i18n";
import { CoverImage } from "./CoverImage";
import { FailureAction, SourceName } from "./MigrateMatches";
import { Checkbox } from "@/components/ui/checkbox";
import { cn } from "@/lib/utils";

/** What moves to the new copy, and what happens to the old one. */
export interface MigrateOptions {
  chapters: boolean;
  category: boolean;
  details: boolean;
  removeOriginal: boolean;
  deleteDownloads: boolean;
}

function Copy({ label, cover, title, source, icon }: { label: string; cover: string | null; title: string; source: string; icon: string | null }) {
  return (
    <th scope="col" className="pb-3 pe-4 text-start align-top font-normal last:pe-0">
      <span className="flex gap-3">
        <span className="block h-[104px] w-[70px] shrink-0 overflow-hidden rounded-control bg-surface">
          <CoverImage src={cover} alt="" />
        </span>
        <span className="flex min-w-0 flex-col gap-0.5">
          <span className="text-meta text-muted-foreground">{label}</span>
          <span dir="auto" className="line-clamp-3 text-body font-medium wrap-anywhere text-foreground">{title}</span>
          <SourceName name={source} icon={icon} />
        </span>
      </span>
    </th>
  );
}

function Row({ label, current, next }: { label: string; current: ReactNode; next: ReactNode }) {
  return (
    <tr className="align-baseline">
      <th scope="row" className="py-1.5 pe-4 text-start text-meta font-normal text-muted-foreground">{label}</th>
      <td className="py-1.5 pe-4 text-body text-foreground tabular-nums">{current}</td>
      <td className="py-1.5 text-body text-foreground tabular-nums">{next}</td>
    </tr>
  );
}

/** A value and how it differs from the current copy; amber when something would be missing. */
function Difference({ value, note, warn }: { value: string; note: string | null; warn?: boolean }) {
  return (
    <span className="flex flex-wrap gap-x-2">
      {value}
      {note && <span className={warn ? "text-warn" : "text-muted-foreground"}>{note}</span>}
    </span>
  );
}

function Option({ checked, disabled, onChange, children }: { checked: boolean; disabled?: boolean; onChange: (checked: boolean) => void; children: ReactNode }) {
  return (
    <label className={cn("flex min-h-7 cursor-default items-center gap-2.5 text-body text-foreground", disabled && "opacity-60")}>
      <Checkbox checked={checked} disabled={disabled} onCheckedChange={(v) => onChange(v === true)} />
      <span>{children}</span>
    </label>
  );
}

/** The current copy beside the chosen one, then what to carry over. */
export function MigrateComparison({
  book,
  sourceName,
  sourceIcon,
  match,
  matchIcon,
  migration,
  coverBaseUrl,
  hiddenShelf,
  options,
  verifying,
  offline,
  onOptions,
  onVerify,
  onRetry,
}: {
  book: SavedBook;
  sourceName: string;
  sourceIcon: string | null;
  match: MigrationMatch;
  matchIcon: string | null;
  migration: MigrationState | null;
  coverBaseUrl: string | null;
  /** The novel is on a hidden shelf, where its new copy stays too. */
  hiddenShelf: boolean;
  options: MigrateOptions;
  verifying: boolean;
  offline: boolean;
  onOptions: (options: MigrateOptions) => void;
  onVerify: () => void;
  onRetry: () => void;
}) {
  const { t, lang } = useI18n();
  const headingId = useId();
  const date = useMemo(() => new Intl.DateTimeFormat(lang, { month: "short", day: "numeric", year: "numeric" }), [lang]);
  // A comparison of another match may still be in the state while this one starts to load.
  const loaded = migration?.preview;
  const preview = loaded?.targetSourceId === match.sourceId && loaded.targetNovel.url === match.novel.url ? loaded : null;
  const failure = migration?.previewFailure ?? null;
  const updated = (at: number | null) => (at ? date.format(at) : t("detail.unknown"));
  const set = (change: Partial<MigrateOptions>) => onOptions({ ...options, ...change });
  const skeleton = <span aria-hidden className="inline-block h-3.5 w-2/3 rounded bg-surface align-middle animate-shimmer" />;

  const chapterGap = preview ? preview.targetChapterCount - book.totalChapters : 0;
  const lost = preview ? preview.sourceReadCount - preview.matchedReadCount : 0;
  const next = preview && (options.chapters ? preview.targetNextChapter : preview.targetFirstChapter);
  const resume = book.chapters?.find((c) => c.url === book.resumeChapterUrl)?.name;

  return (
    <div className="flex flex-col gap-4">
      <table aria-busy={!preview && !failure} className="w-full table-fixed">
        <colgroup>
          <col className="w-28" />
          <col />
          <col />
        </colgroup>
        <thead>
          <tr>
            <td />
            <Copy label={t("migrate.current")} cover={coverUrl(coverBaseUrl, book.novel.thumbnailUrl)} title={book.novel.title} source={sourceName} icon={sourceIcon} />
            <Copy
              label={t("migrate.new")}
              cover={coverUrl(coverBaseUrl, preview?.targetNovel.thumbnailUrl ?? match.novel.thumbnailUrl)}
              title={preview?.targetNovel.title ?? match.novel.title}
              source={match.sourceName}
              icon={matchIcon}
            />
          </tr>
        </thead>
        {!failure && (
          <tbody>
            <Row
              label={t("detail.chapters")}
              current={formatCount(book.totalChapters)}
              next={
                preview ? (
                  <Difference
                    value={formatCount(preview.targetChapterCount)}
                    note={
                      chapterGap === 0
                        ? null
                        : t(chapterGap > 0 ? "migrate.more" : "migrate.fewer", { count: formatCount(Math.abs(chapterGap)) })
                    }
                    warn={chapterGap < 0}
                  />
                ) : skeleton
              }
            />
            <Row label={t("updates.lastUpdated")} current={preview ? updated(preview.sourceUpdatedAt) : skeleton} next={preview ? updated(preview.targetUpdatedAt) : skeleton} />
            <Row
              label={t("detail.chapterRead")}
              current={formatCount(book.readCount)}
              next={
                preview ? (
                  options.chapters ? (
                    <Difference
                      value={formatCount(preview.matchedReadCount)}
                      note={lost > 0 ? t("migrate.lost", { count: formatCount(lost) }) : null}
                      warn
                    />
                  ) : (
                    formatCount(0)
                  )
                ) : skeleton
              }
            />
            <Row
              label={t("migrate.nextToRead")}
              current={<span dir="auto" className="line-clamp-2 wrap-anywhere">{preview?.sourceNextChapter ?? resume ?? "–"}</span>}
              next={preview ? <span dir="auto" className="line-clamp-2 wrap-anywhere">{next ?? "–"}</span> : skeleton}
            />
          </tbody>
        )}
      </table>

      {failure && (
        <div role="alert" className="flex items-center gap-3">
          <div className="min-w-0 flex-1">
            <div className="text-body font-medium text-foreground">{t("migrate.loadFailed")}</div>
            <div className="text-meta text-muted-foreground">{t(`migrate.failure.${failure.kind}`)}</div>
          </div>
          <FailureAction failure={failure} busy={migration!.previewLoading} verifying={verifying} offline={offline} onVerify={onVerify} onRetry={onRetry} />
        </div>
      )}

      {preview?.namesDiffer && (
        <p role="note" className="flex items-center gap-2 rounded-control bg-warn-soft px-3 py-2 text-meta text-warn">
          <TriangleAlert aria-hidden className="size-4 shrink-0" />
          {t("migrate.namesDiffer")}
        </p>
      )}

      {!failure && (
        <div className="grid grid-cols-2 gap-x-6 border-t border-border pt-4">
          <fieldset aria-labelledby={`${headingId}-carry`}>
            <h3 id={`${headingId}-carry`} className="mb-1 text-meta font-semibold text-muted-foreground">{t("migrate.carryOver")}</h3>
            <Option checked={options.chapters} onChange={(chapters) => set({ chapters })}>{t("migrate.carryRead")}</Option>
            <Option checked={options.category || hiddenShelf} disabled={hiddenShelf} onChange={(category) => set({ category })}>
              {t("detail.category")}
            </Option>
            <Option checked={options.details} onChange={(details) => set({ details })}>{t("migrate.carryDetails")}</Option>
          </fieldset>
          <fieldset aria-labelledby={`${headingId}-old`}>
            <h3 id={`${headingId}-old`} className="mb-1 truncate text-meta font-semibold text-muted-foreground">{t("migrate.oldCopy", { source: sourceName })}</h3>
            <Option checked={options.removeOriginal} onChange={(removeOriginal) => set({ removeOriginal })}>
              {t("library.removeFromLibrary")}
            </Option>
            {book.downloadedCount > 0 && (
              <Option checked={options.deleteDownloads} onChange={(deleteDownloads) => set({ deleteDownloads })}>
                {t("migrate.deleteDownloads", { count: book.downloadedCount })}
              </Option>
            )}
          </fieldset>
        </div>
      )}
    </div>
  );
}
