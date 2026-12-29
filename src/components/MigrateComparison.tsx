import { useId, useMemo, type ReactNode } from "react";
import { TriangleAlert } from "lucide-react";
import type { MigrationPreview, SavedBook, SourceFailure } from "../api/types";
import { coverUrl } from "../api/client";
import type { VisitEnd } from "../utils/browserCheck";
import type { MigrationMatch } from "../utils/migration";
import { isMultiLanguage, languageLabel } from "../utils/extensionFilters";
import { formatCount } from "../utils/format";
import { useI18n } from "../i18n";
import { CoverImage } from "./CoverImage";
import { FailureAction, failureText, SourceName } from "./MigrateMatches";
import { Button } from "@/components/ui/button";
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

function Copy({ label, cover, title, source, icon }: { label: string; cover: string | null; title: string; source: string | null; icon: string | null }) {
  return (
    <th scope="col" className="pb-3 pe-4 text-start align-top font-normal last:pe-0">
      <span className="flex gap-3">
        <span className="block h-[104px] w-[70px] shrink-0 overflow-hidden rounded-control bg-surface">
          <CoverImage src={cover} alt="" />
        </span>
        <span className="flex min-w-0 flex-col gap-0.5">
          <span className="text-meta text-muted-foreground">{label}</span>
          <span dir="auto" className="line-clamp-3 text-body font-medium wrap-anywhere text-foreground">{title}</span>
          {source && <SourceName name={source} icon={icon} />}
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
  sourceIsBook,
  matchIsBook,
  preview,
  failure,
  coverBaseUrl,
  hiddenShelf,
  options,
  verifying,
  visited,
  offline,
  onOptions,
  onVerify,
  onSignIn,
  onSettings,
  onRetry,
  onSearchAgain,
}: {
  book: SavedBook;
  sourceName: string;
  sourceIcon: string | null;
  match: MigrationMatch;
  matchIcon: string | null;
  /** Whether each copy is a whole book, which its file splits into chapters. */
  sourceIsBook: boolean;
  matchIsBook: boolean;
  /** What the new copy's source says about it; null while it loads. */
  preview: MigrationPreview | null;
  /** Why the new copy, or its file, could not be loaded. */
  failure: SourceFailure | null;
  coverBaseUrl: string | null;
  /** The novel is on a hidden shelf, where its new copy stays too. */
  hiddenShelf: boolean;
  options: MigrateOptions;
  verifying: boolean;
  visited?: VisitEnd;
  offline: boolean;
  onOptions: (options: MigrateOptions) => void;
  onVerify: () => void;
  onSignIn?: () => void;
  onSettings?: () => void;
  onRetry: () => void;
  onSearchAgain: () => void;
}) {
  const { t, lang } = useI18n();
  const headingId = useId();
  const date = useMemo(() => new Intl.DateTimeFormat(lang, { month: "short", day: "numeric", year: "numeric" }), [lang]);
  // The window's title names the source both copies are on.
  const sameSource = match.sourceId === book.sourceId;
  // Its file is not downloaded yet, so nothing is known about its chapters.
  const unknown = preview?.needsDownload ?? false;
  const target = preview?.targetNovel ?? match.novel;
  const updated = (at: number | null) => (at ? date.format(at) : t("detail.unknown"));
  const set = (change: Partial<MigrateOptions>) => onOptions({ ...options, ...change });
  const name = (value: string | null) => <span dir="auto" className="line-clamp-2 wrap-anywhere">{value || "–"}</span>;
  const language = (code: string) => (isMultiLanguage(code) ? "–" : languageLabel(code));
  const skeleton = <span aria-hidden className="inline-block h-3.5 w-2/3 rounded bg-surface align-middle animate-shimmer" />;

  const chapterGap = preview && !unknown ? preview.targetChapterCount - book.totalChapters : 0;
  const lost = preview && !unknown ? preview.sourceReadCount - preview.matchedReadCount : 0;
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
            <Copy label={t("migrate.current")} cover={coverUrl(coverBaseUrl, book.novel.thumbnailUrl)} title={book.novel.title} source={sameSource ? null : sourceName} icon={sourceIcon} />
            <Copy
              label={t("migrate.new")}
              cover={coverUrl(coverBaseUrl, target.thumbnailUrl)}
              title={target.title}
              source={sameSource ? null : match.sourceName}
              icon={matchIcon}
            />
          </tr>
        </thead>
        {!failure && (
          <tbody>
            <Row
              label={t("detail.chapters")}
              current={sourceIsBook && book.totalChapters === 0 ? "–" : formatCount(book.totalChapters)}
              next={
                unknown ? (
                  <span className="text-muted-foreground">{t("migrate.afterDownload")}</span>
                ) : preview ? (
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
            {!(sourceIsBook && matchIsBook) && <Row label={t("updates.lastUpdated")} current={preview ? updated(preview.sourceUpdatedAt) : skeleton} next={preview ? updated(preview.targetUpdatedAt) : skeleton} />}
            <Row
              label={t("detail.chapterRead")}
              current={formatCount(book.readCount)}
              next={
                unknown ? "–" : preview ? (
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
            {(sourceIsBook || matchIsBook) && (
              <>
                <Row label={t("detail.fieldAuthor")} current={name(book.novel.author)} next={name(target.author)} />
                <Row label={t("nu.factLanguage")} current={language(book.novel.lang)} next={language(target.lang)} />
              </>
            )}
          </tbody>
        )}
      </table>

      {failure && (
        <div role="alert" className="flex min-w-0 flex-col gap-3">
          <div className="min-w-0 wrap-anywhere">
            <div className="text-body font-medium text-foreground">{t(unknown ? "migrate.downloadFailed" : "migrate.loadFailed")}</div>
            <div dir="auto" className="text-meta text-muted-foreground">{failureText(t, failure, visited)}</div>
          </div>
          <div className="flex flex-wrap items-center justify-end gap-2 [&_button]:h-auto [&_button]:min-h-8 [&_button]:max-w-full [&_button]:whitespace-normal [&_button]:wrap-anywhere">
            {onSettings && failure.kind !== "BROWSER_CHECK" && (
              <Button variant="ghost" disabled={verifying} onClick={onSettings}>{t("browse.sourceSettings")}</Button>
            )}
            {failure.kind !== "BROWSER_CHECK" && (
              <Button disabled={offline || verifying} onClick={onSearchAgain}>{t("migrate.searchAgain")}</Button>
            )}
            <FailureAction failure={failure} busy={false} verifying={verifying} visited={visited} offline={offline} onVerify={onVerify} onSignIn={onSignIn} onRetry={onRetry} />
          </div>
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
            <h3 id={`${headingId}-old`} className="mb-1 truncate text-meta font-semibold text-muted-foreground">{sameSource ? t("migrate.currentCopy") : t("migrate.oldCopy", { source: sourceName })}</h3>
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
