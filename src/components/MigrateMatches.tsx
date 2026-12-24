import { useEffect, useRef, useState, type ReactNode } from "react";
import { ChevronDown, ChevronRight, ChevronUp, Loader2 } from "lucide-react";
import type { BrowseSource, MigrationResult, MigrationState, SavedBook, SourceFailure } from "../api/types";
import { coverUrl } from "../api/client";
import { migrationMatches, migrationSummary, togglePicked, type MigrationMatch } from "../utils/migration";
import { formatCount } from "../utils/format";
import { useI18n } from "../i18n";
import { CoverThumb } from "./CoverThumb";
import { SearchPill } from "./SearchPill";
import { SourceIcon } from "./SourceIcon";
import { SuggestionField } from "./SuggestionField";
import { CoverListSkeleton } from "./Skeletons";
import { Button } from "@/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuCheckboxItem,
  DropdownMenuContent,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";

export type SourceIconFor = (source: Pick<BrowseSource, "pkg"> | undefined) => string | null;

export function SourceName({ name, icon, children }: { name: string; icon: string | null; children?: ReactNode }) {
  return (
    <span className="flex min-w-0 items-center gap-1.5 text-meta text-muted-foreground">
      <SourceIcon name={name} src={icon} size="xs" />
      <span dir="auto" className="truncate">{name}</span>
      {children}
    </span>
  );
}

/** What is being moved, and the search for where to. It stays put while the matches scroll. */
export function MigrateSearch({
  book,
  sourceName,
  sourceIcon,
  coverBaseUrl,
  query,
  titles,
  candidates,
  picked,
  iconFor,
  offline,
  onSearch,
  onPick,
}: {
  book: SavedBook;
  sourceName: string;
  sourceIcon: string | null;
  coverBaseUrl: string | null;
  query: string;
  /** Other titles this novel goes by. */
  titles: string[];
  candidates: BrowseSource[];
  /** The only sources shown; empty for all of them. */
  picked: string[];
  iconFor: SourceIconFor;
  offline: boolean;
  onSearch: (query: string) => void;
  onPick: (picked: string[]) => void;
}) {
  const { t } = useI18n();
  const [draft, setDraft] = useState(query);
  const [active, setActive] = useState(false);
  const inputRef = useRef<HTMLInputElement>(null);
  useEffect(() => setDraft(query), [query]);
  const text = draft.trim();
  const ids = candidates.map((s) => s.sourceId);
  const search = (value: string) => {
    if (!value.trim() || offline) return;
    setDraft(value.trim());
    setActive(false);
    onSearch(value.trim());
  };

  return (
    <div className="flex flex-col gap-3">
      <div className="flex items-center gap-3">
        <CoverThumb src={coverUrl(coverBaseUrl, book.novel.thumbnailUrl)} />
        <div className="min-w-0 flex-1">
          <div dir="auto" className="truncate text-body font-medium text-foreground">{book.novel.title}</div>
          <SourceName name={sourceName} icon={sourceIcon}>
            <span className="ms-2.5 shrink-0 tabular-nums">{t("common.chapterCount", { count: book.totalChapters })}</span>
            <span className="ms-2.5 shrink-0 tabular-nums">{t("migrate.readCount", { count: formatCount(book.readCount) })}</span>
          </SourceName>
        </div>
      </div>
      <div className="flex items-center gap-2">
        <SuggestionField
          title={t("migrate.otherTitles")}
          items={titles}
          open={active && titles.length > 0}
          onClose={() => setActive(false)}
          onPick={search}
          inputRef={inputRef}
        >
          <SearchPill
            ref={inputRef}
            value={draft}
            onChange={(value) => {
              setDraft(value);
              setActive(!value);
            }}
            onSubmit={() => search(draft)}
            onActivate={() => setActive(!text || text === query)}
            placeholder={t("migrate.searchPlaceholder")}
            trailing={
              text && text !== query ? (
                <Button size="sm" variant="primary" className="-me-2 h-6" disabled={offline} onClick={() => search(draft)}>
                  {t("common.search")}
                </Button>
              ) : null
            }
          />
        </SuggestionField>
        {candidates.length > 1 && (
          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <Button variant="control">
                {picked.length === 0 ? t("library.allSources") : t("migrate.sourceCount", { count: picked.length })}
                <ChevronDown />
              </Button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="end" className="max-w-72">
              <DropdownMenuCheckboxItem checked={picked.length === 0} onSelect={(e) => e.preventDefault()} onCheckedChange={() => onPick([])}>
                {t("library.allSources")}
              </DropdownMenuCheckboxItem>
              <DropdownMenuSeparator />
              {candidates.map((source) => (
                <DropdownMenuCheckboxItem
                  key={source.sourceId}
                  checked={picked.includes(source.sourceId)}
                  // Several can be picked before the menu closes.
                  onSelect={(e) => e.preventDefault()}
                  onCheckedChange={() => onPick(togglePicked(picked, source.sourceId, ids))}
                >
                  <SourceIcon name={source.name} src={iconFor(source)} size="xs" />
                  <span className="min-w-0 truncate">{source.name}</span>
                </DropdownMenuCheckboxItem>
              ))}
            </DropdownMenuContent>
          </DropdownMenu>
        )}
      </div>
    </div>
  );
}

/** One flat list of matches. New ones only ever join at the end. */
export function MigrateMatches({
  migration,
  picked,
  sources,
  iconFor,
  coverBaseUrl,
  nextTitle,
  offline,
  onChoose,
  onSearch,
}: {
  migration: MigrationState | null;
  picked: string[];
  sources: BrowseSource[];
  iconFor: SourceIconFor;
  coverBaseUrl: string | null;
  /** Another title to offer when nothing matched. */
  nextTitle: string | null;
  offline: boolean;
  onChoose: (match: MigrationMatch) => void;
  onSearch: (query: string) => void;
}) {
  const { t } = useI18n();
  if (migration && migration.candidates.length === 0) {
    return <p className="py-10 text-center text-body text-muted-foreground">{t("migrate.noSources")}</p>;
  }
  const matches = migrationMatches(migration?.results ?? [], picked);
  const waiting = !migration || migrationSummary(migration, picked).waiting > 0;
  if (matches.length === 0 && !waiting) {
    return (
      <div className="flex flex-col items-center gap-1 py-14 text-center">
        <h3 className="text-body font-semibold text-foreground">{t("reader.noMatches")}</h3>
        <p className="text-body text-muted-foreground">{t("migrate.noMatchesHint")}</p>
        {nextTitle && (
          <Button className="mt-3 max-w-full" disabled={offline} onClick={() => onSearch(nextTitle)}>
            <span className="truncate">{t("migrate.searchFor", { title: nextTitle })}</span>
          </Button>
        )}
      </div>
    );
  }
  return (
    <>
      <ul className="-mx-2">
        {matches.map((match) => (
          <li key={`${match.sourceId} ${match.novel.url}`}>
            <button
              type="button"
              data-match={`${match.sourceId} ${match.novel.url}`}
              disabled={offline}
              onClick={() => onChoose(match)}
              className="flex w-full cursor-default items-center gap-3 rounded-control px-2 py-1.5 text-start transition-colors hover:bg-highlight disabled:opacity-50"
            >
              <CoverThumb src={coverUrl(coverBaseUrl, match.novel.thumbnailUrl)} />
              <span className="min-w-0 flex-1">
                <span dir="auto" className="line-clamp-2 text-body font-medium text-foreground">{match.novel.title}</span>
                <SourceName name={match.sourceName} icon={iconFor(sources.find((s) => s.sourceId === match.sourceId))} />
              </span>
              <ChevronRight className="size-4 shrink-0 text-faint rtl:-scale-x-100" />
            </button>
          </li>
        ))}
      </ul>
      {waiting && <CoverListSkeleton count={Math.max(1, 4 - matches.length)} />}
    </>
  );
}

/** What fixes a source's [failure]: a browser check is verified, anything else is asked again. */
export function FailureAction({
  failure,
  busy,
  verifying,
  offline,
  size,
  onVerify,
  onRetry,
}: {
  failure: SourceFailure;
  /** Asked again and not answered yet. */
  busy: boolean;
  /** Its browser window is open. */
  verifying: boolean;
  offline: boolean;
  size?: "sm";
  onVerify: () => void;
  onRetry: () => void;
}) {
  const { t } = useI18n();
  const check = failure.kind === "BROWSER_CHECK" && failure.url && failure.site;
  return (
    <Button size={size} disabled={offline || busy || verifying} onClick={check ? onVerify : onRetry}>
      {(busy || verifying) && <Loader2 className="animate-spin" />}
      {verifying ? t("migrate.waiting") : check ? t("sourceBrowser.verifyInBrowser") : t("common.tryAgain")}
    </Button>
  );
}

/** One quiet line for the sources that gave nothing. It opens upwards, so the line stays under the pointer. */
export function MigrateSources({
  migration,
  picked,
  sources,
  iconFor,
  open,
  verifying,
  offline,
  onToggle,
  onVerify,
  onRetry,
  onSettings,
}: {
  migration: MigrationState;
  picked: string[];
  sources: BrowseSource[];
  iconFor: SourceIconFor;
  open: boolean;
  /** The source whose browser window is open. */
  verifying: string | null;
  offline: boolean;
  onToggle: () => void;
  onVerify: (result: MigrationResult) => void;
  onRetry: (sourceId: string) => void;
  onSettings: (sourceId: string) => void;
}) {
  const { t, lang } = useI18n();
  const { failed, empty, waiting } = migrationSummary(migration, picked);
  if (waiting > 0) {
    return (
      <p role="status" className="flex h-7 items-center text-meta text-muted-foreground tabular-nums">
        {t("migrate.searching", { count: waiting })}
      </p>
    );
  }
  return (
    <div className="flex min-h-0 w-full flex-col gap-2">
      {open && (
        <div id="migrate-sources" className="flex max-h-[34vh] flex-col gap-3 overflow-y-auto pb-1">
          {failed.length > 0 && (
            <ul className="flex flex-col gap-2">
              {failed.map((result) => {
                const source = sources.find((s) => s.sourceId === result.sourceId);
                return (
                  <li key={result.sourceId} className="flex min-h-9 items-center gap-2.5">
                    <SourceIcon name={result.name} src={iconFor(source)} />
                    <div className="min-w-0 flex-1">
                      <div dir="auto" className="truncate text-body font-medium text-foreground">{result.name}</div>
                      <div className="text-meta text-muted-foreground">{t(`migrate.failure.${result.failure!.kind}`)}</div>
                    </div>
                    {source?.configurable && result.failure!.kind !== "BROWSER_CHECK" && (
                      <Button size="sm" variant="ghost" onClick={() => onSettings(result.sourceId)}>
                        {t("browse.sourceSettings")}
                      </Button>
                    )}
                    <FailureAction
                      size="sm"
                      failure={result.failure!}
                      busy={migration.searching.includes(result.sourceId)}
                      verifying={verifying === result.sourceId}
                      offline={offline}
                      onVerify={() => onVerify(result)}
                      onRetry={() => onRetry(result.sourceId)}
                    />
                  </li>
                );
              })}
            </ul>
          )}
          {empty.length > 0 && (
            <p className="text-meta text-muted-foreground">
              {t("migrate.noMatchesIn", { sources: new Intl.ListFormat(lang).format(empty.map((r) => r.name)) })}
            </p>
          )}
        </div>
      )}
      <button
        type="button"
        aria-expanded={open}
        aria-controls="migrate-sources"
        onClick={onToggle}
        className="-ms-1.5 flex h-7 cursor-default items-center gap-1.5 self-start rounded-control px-1.5 text-meta text-muted-foreground hover:bg-highlight hover:text-foreground"
      >
        {failed.length > 0 ? t("migrate.failedSources", { count: failed.length }) : t("migrate.emptySources", { count: empty.length })}
        {open ? <ChevronDown className="size-3.5" /> : <ChevronUp className="size-3.5" />}
      </button>
    </div>
  );
}
