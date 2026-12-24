import { useCallback, useEffect, useLayoutEffect, useRef, useState } from "react";
import { ArrowLeft, Loader2 } from "lucide-react";
import type { ReaderState, SavedBook, SourceFailure } from "../api/types";
import { rpc } from "../api/client";
import { onSourceBrowserClosed, openSourceBrowser } from "../api/sourceBrowser";
import { verifyBrowserOptions, verifyOutcome } from "../utils/browserCheck";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { candidateSources, migrationSummary, otherTitles, unsearchedSources, type MigrationMatch } from "../utils/migration";
import { bookInfoFor } from "../utils/novelUpdates";
import { useI18n } from "../i18n";
import { MigrateComparison, type MigrateOptions } from "./MigrateComparison";
import { MigrateMatches, MigrateSearch, MigrateSources } from "./MigrateMatches";
import { ModalDialog } from "./ModalDialog";
import { useSourceIcons } from "./SourceIcon";
import { useToast } from "./Toast";
import { Button } from "@/components/ui/button";
import { IconButton } from "@/components/ui/icon-button";

/** Moves a novel to another source in two steps: find its copy there, then compare the two and migrate. */
export function MigrateModal({
  state,
  book,
  sourceName,
  coverBaseUrl,
  onClose,
}: {
  state: ReaderState;
  book: SavedBook;
  sourceName: string;
  coverBaseUrl: string | null;
  onClose: () => void;
}) {
  const { showToast } = useToast();
  const { t } = useI18n();
  const [{ contentLanguages }] = useDesktopPrefs();
  const iconFor = useSourceIcons(state.extensionRows, coverBaseUrl);
  const { offline, busy, error, sources } = state;
  const migration =
    state.migration?.sourceId === book.sourceId && state.migration.novelUrl === book.novelUrl ? state.migration : null;
  const [picked, setPicked] = useState<string[]>([]);
  const [sourcesOpen, setSourcesOpen] = useState(false);
  const [chosen, setChosen] = useState<MigrationMatch | null>(null);
  const [options, setOptions] = useState<MigrateOptions>({
    chapters: true,
    category: true,
    details: true,
    removeOriginal: true,
    deleteDownloads: false,
  });
  /** The source whose browser check is being verified, and what to ask it again afterwards. */
  const [verifying, setVerifying] = useState<{ sourceId: string; name: string; retry: () => void } | null>(null);
  const verifyingRef = useRef(verifying);
  verifyingRef.current = verifying;
  const [pendingConfirm, setPendingConfirm] = useState<{ match: MigrationMatch; initialError: string | null } | null>(null);
  const sawBusyRef = useRef(false);
  const scroller = useRef<HTMLDivElement | null>(null);
  /** Where the matches were scrolled to, and the match opened from there. */
  const leftMatches = useRef<{ top: number; id: string | null } | null>(null);
  // The window mounts again when a source's settings close.
  const scrollRef = useCallback((element: HTMLDivElement | null) => {
    scroller.current = element;
    if (element) element.scrollTop = leftMatches.current?.top ?? 0;
  }, []);
  const settingsOpen = Boolean(state.sourceSettings);

  const search = (query: string) => {
    if (offline) return;
    setSourcesOpen(false);
    scroller.current?.scrollTo({ top: 0 });
    const sourceIds = picked.length > 0 ? { sourceIds: picked } : {};
    void rpc("startMigration", { query, languages: contentLanguages, ...sourceIds }).catch(() => {});
  };
  const searchSources = (sourceIds: string[]) => void rpc("searchMigrationSources", { sourceIds }).catch(() => {});
  const loadPreview = (match: MigrationMatch) =>
    void rpc("previewMigration", { sourceId: match.sourceId, novelUrl: match.novel.url }).catch(() => {});

  useEffect(() => {
    if (!migration) search(book.novel.title);
    // Once, when the window opens.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // Wait for the sidecar to actually switch to the migrated book before toasting success.
  useEffect(() => {
    if (!pendingConfirm) {
      sawBusyRef.current = false;
      return;
    }
    const { match, initialError } = pendingConfirm;
    if (book.sourceId === match.sourceId && book.novelUrl === match.novel.url) {
      showToast(t("migrate.toast", { source: match.sourceName }), "success");
      setPendingConfirm(null);
      onClose();
      return;
    }
    if (busy) {
      sawBusyRef.current = true;
      return;
    }
    if (sawBusyRef.current || (error != null && error !== initialError)) setPendingConfirm(null);
  }, [pendingConfirm, book.sourceId, book.novelUrl, busy, error, showToast, onClose]);

  useEffect(
    () =>
      onSourceBrowserClosed((event) => {
        const pending = verifyingRef.current;
        if (!event.closed || !pending) return;
        setVerifying(null);
        if (event.error) return;
        if (verifyOutcome(event, true) === "retry") pending.retry();
        else showToast(t("sourceBrowser.noNewCookies", { source: pending.name }), "info");
      }),
    [showToast, t],
  );

  // Going back returns to the same place in the matches, and the focus never leaves the window.
  useLayoutEffect(() => {
    const element = scroller.current;
    const left = leftMatches.current;
    if (!element || !left) return;
    element.scrollTop = chosen ? 0 : left.top;
    const dialog = element.closest<HTMLElement>('[role="dialog"]');
    const target = chosen || !left.id ? null : dialog?.querySelector<HTMLElement>(`[data-match="${CSS.escape(left.id)}"]`);
    (target ?? dialog)?.focus({ preventScroll: true });
  }, [chosen]);

  const choose = (match: MigrationMatch) => {
    leftMatches.current = { top: scroller.current?.scrollTop ?? 0, id: `${match.sourceId} ${match.novel.url}` };
    setChosen(match);
    loadPreview(match);
  };
  const openSettings = (sourceId: string) => {
    leftMatches.current = { top: scroller.current?.scrollTop ?? 0, id: null };
    void rpc("openSourceSettings", { sourceId }).catch(() => {});
  };
  const back = () => {
    setChosen(null);
    void rpc("clearMigrationPreview").catch(() => {});
  };
  const close = () => {
    setPendingConfirm(null);
    void rpc("cancelMigration").catch(() => {});
    onClose();
  };
  const pick = (next: string[]) => {
    setPicked(next);
    const missing = migration ? unsearchedSources(migration, next) : [];
    if (missing.length > 0 && !offline) searchSources(missing);
  };
  const verify = (sourceId: string, name: string, failure: SourceFailure, retry: () => void) => {
    if (!failure.url || !failure.site) return;
    setVerifying({ sourceId, name, retry });
    const challenge = { url: failure.url, site: failure.site, retryable: true, error: null };
    openSourceBrowser({ ...verifyBrowserOptions(challenge, name, t("sourceBrowser.verifyTitle", { source: name })), retries: true }).catch((err) => {
      setVerifying(null);
      showToast(String(err), "error");
    });
  };
  const migrate = () => {
    if (!chosen) return;
    sawBusyRef.current = false;
    setPendingConfirm({ match: chosen, initialError: error });
    void rpc("confirmMigration", {
      migrateChapters: options.chapters,
      migrateCategory: options.category,
      migrateRating: options.details,
      deleteOld: options.removeOriginal,
      deleteDownloads: options.deleteDownloads && book.downloadedCount > 0,
    }).catch(() => setPendingConfirm(null));
  };

  // A source's settings take this window's place, and closing them comes back to it as it was.
  if (settingsOpen) return null;

  const window = "h-[min(640px,calc(100vh-48px))] max-h-none w-[640px] max-w-[calc(100vw-32px)]";
  const sourceIcon = iconFor(sources.find((s) => s.sourceId === book.sourceId));

  if (chosen) {
    const confirming = busy || pendingConfirm != null;
    return (
      <ModalDialog
        title={t("migrate.to", { source: chosen.sourceName })}
        onClose={close}
        leading={
          !confirming && (
            <IconButton label={t("common.back")} className="-my-0.5 -ms-2" onClick={back}>
              <ArrowLeft className="rtl:-scale-x-100" />
            </IconButton>
          )
        }
        widthClass={window}
        scrollRef={scrollRef}
        footerClass="justify-end border-t border-border pt-3"
        footer={
          <Button variant="primary" size="lg" disabled={confirming || !migration?.preview} onClick={migrate}>
            {confirming && <Loader2 className="animate-spin" />}
            {t("migrate.action")}
          </Button>
        }
      >
        <MigrateComparison
          book={book}
          sourceName={sourceName}
          sourceIcon={sourceIcon}
          match={chosen}
          matchIcon={iconFor(sources.find((s) => s.sourceId === chosen.sourceId))}
          migration={migration}
          coverBaseUrl={coverBaseUrl}
          hiddenShelf={state.categories.some((c) => c.id === book.categoryId && c.isHidden)}
          options={options}
          verifying={verifying?.sourceId === chosen.sourceId}
          offline={offline}
          onOptions={setOptions}
          onVerify={() => verify(chosen.sourceId, chosen.sourceName, migration!.previewFailure!, () => loadPreview(chosen))}
          onRetry={() => loadPreview(chosen)}
        />
      </ModalDialog>
    );
  }

  const query = migration?.query ?? book.novel.title;
  const summary = migration && migrationSummary(migration, picked);
  const titles = otherTitles(book, bookInfoFor(state.novelUpdates?.book ?? null, book.sourceId, book.novelUrl), query);
  return (
    <ModalDialog
      title={t("detail.migrateToAnother")}
      onClose={close}
      widthClass={window}
      scrollRef={scrollRef}
      footerClass="border-t border-border pt-3"
      header={
        <MigrateSearch
          book={book}
          sourceName={sourceName}
          sourceIcon={sourceIcon}
          coverBaseUrl={coverBaseUrl}
          query={query}
          titles={titles}
          candidates={candidateSources(migration, sources)}
          picked={picked}
          iconFor={iconFor}
          offline={offline}
          onSearch={search}
          onPick={pick}
        />
      }
      footer={
        migration && summary && summary.waiting + summary.failed.length + summary.empty.length > 0 ? (
          <MigrateSources
            migration={migration}
            picked={picked}
            sources={sources}
            iconFor={iconFor}
            open={sourcesOpen}
            verifying={verifying?.sourceId ?? null}
            offline={offline}
            onToggle={() => setSourcesOpen((open) => !open)}
            onVerify={(result) => verify(result.sourceId, result.name, result.failure!, () => searchSources([result.sourceId]))}
            onRetry={(sourceId) => searchSources([sourceId])}
            onSettings={openSettings}
          />
        ) : undefined
      }
    >
      <MigrateMatches
        migration={migration}
        picked={picked}
        sources={sources}
        iconFor={iconFor}
        coverBaseUrl={coverBaseUrl}
        nextTitle={titles[0] ?? null}
        offline={offline}
        onChoose={choose}
        onSearch={search}
      />
    </ModalDialog>
  );
}
