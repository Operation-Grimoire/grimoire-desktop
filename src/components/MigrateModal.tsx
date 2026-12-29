import { useCallback, useEffect, useLayoutEffect, useRef, useState } from "react";
import { ArrowLeft, Loader2 } from "lucide-react";
import type { ReaderState, SavedBook, SourceFailure } from "../api/types";
import { rpc } from "../api/client";
import { onSourceBrowserClosed, openSourceBrowser, sourceLoginOptions } from "../api/sourceBrowser";
import { BrowserVisits, forgetUnsaved, verifyBrowserOptions, type VisitEnd } from "../utils/browserCheck";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { candidateSources, migrationSummary, otherTitles, previewOf, unsearchedSources, type MigrationMatch } from "../utils/migration";
import { bookInfoFor } from "../utils/novelUpdates";
import { useI18n } from "../i18n";
import { MigrateComparison, type MigrateOptions } from "./MigrateComparison";
import { MigrateMatches, MigrateSearch, MigrateSources } from "./MigrateMatches";
import { ModalDialog } from "./ModalDialog";
import { useSourceIcons } from "./SourceIcon";
import { useToast } from "./Toast";
import { Button } from "@/components/ui/button";
import { IconButton } from "@/components/ui/icon-button";

/** Moves a novel to another copy in two steps: find it on this or another source, then compare the two and migrate. */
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
  /** The sources whose browser check or sign-in is open in the source browser. */
  const [verifying, setVerifying] = useState<string[]>([]);
  /** How each source's last visit ended. */
  const [visited, setVisited] = useState<Record<string, VisitEnd>>({});
  const visits = useRef(new BrowserVisits());
  /** The sources asked again whose answer is still to be shown, and whether they were seen searching. */
  const awaited = useRef(new Map<string, boolean>());
  const [pendingConfirm, setPendingConfirm] = useState<{ match: MigrationMatch; initialError: string | null } | null>(null);
  const sawBusyRef = useRef(false);
  /** The source this window was opened on; the book in the state is the new copy once it moved. */
  const from = useRef(book.sourceId);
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
    setVisited((before) => forgetUnsaved(before));
    const sourceIds = picked.length > 0 ? { sourceIds: picked } : {};
    void rpc("startMigration", { query, languages: contentLanguages, ...sourceIds }).catch(() => {});
  };
  const searchSources = (sourceIds: string[]) => {
    setVisited((before) => forgetUnsaved(before, sourceIds));
    void rpc("searchMigrationSources", { sourceIds }).catch(() => {});
  };
  const searchAgain = (sourceId: string) => {
    awaited.current.set(sourceId, false);
    searchSources([sourceId]);
  };
  const loadPreview = (match: MigrationMatch) => {
    setVisited((before) => forgetUnsaved(before, [match.sourceId]));
    void rpc("previewMigration", { sourceId: match.sourceId, novelUrl: match.novel.url }).catch(() => {});
  };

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
      showToast(match.sourceId === from.current ? t("migrate.toastSame") : t("migrate.toast", { source: match.sourceName }), "success");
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

  // Whatever the visit changed: a site can open without showing its check, which leaves the browser's cookies as they were.
  useEffect(
    () =>
      onSourceBrowserClosed((event) => {
        const outcomes: Record<string, VisitEnd> = {};
        const finished = visits.current.finish(event, (id, end) => { outcomes[id] = end; });
        if (finished.length === 0) return;
        setVerifying([]);
        setVisited((before) => ({ ...before, ...outcomes }));
      }),
    [],
  );

  // What a source asked again finds joins the end of the list, so bring it into view.
  useEffect(() => {
    if (!migration) return;
    for (const [sourceId, searching] of awaited.current) {
      if (migration.searching.includes(sourceId)) awaited.current.set(sourceId, true);
      else if (searching) {
        awaited.current.delete(sourceId);
        scroller.current?.querySelector(`[data-match^="${CSS.escape(sourceId)} "]`)?.scrollIntoView({ block: "nearest" });
      }
    }
  }, [migration]);

  // Going back returns to the same place in the matches, and the focus never leaves the window.
  useLayoutEffect(() => {
    const element = scroller.current;
    const left = leftMatches.current;
    if (!element || !left) return;
    element.scrollTop = chosen ? 0 : left.top;
    const dialog = element.closest<HTMLElement>('[role="dialog"]');
    const target = chosen || !left.id ? null : dialog?.querySelector<HTMLElement>(`[data-match="${CSS.escape(left.id)}"]`);
    (target ?? dialog)?.focus({ preventScroll: true });
  }, [chosen, settingsOpen]);

  const choose = (match: MigrationMatch) => {
    leftMatches.current = { top: scroller.current?.scrollTop ?? 0, id: `${match.sourceId} ${match.novel.url}` };
    setChosen(match);
    loadPreview(match);
  };
  const openSettings = (sourceId: string) => {
    if (!chosen) leftMatches.current = { top: scroller.current?.scrollTop ?? 0, id: null };
    void rpc("openSourceSettings", { sourceId }).catch(() => {});
  };
  const back = () => {
    if (chosen) endVisit(chosen.sourceId);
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
  const visit = (sourceId: string, options: Parameters<typeof openSourceBrowser>[0], retry: () => void) => {
    setVisited((before) => forgetUnsaved(before, [sourceId]));
    const onHandoff = visits.current.add(sourceId, retry);
    setVerifying(visits.current.open);
    openSourceBrowser({ ...options, retries: true, onHandoff }).catch((err) => {
      endVisit(sourceId);
      showToast(String(err), "error");
    });
  };
  const endVisit = (sourceId: string) => {
    visits.current.drop(sourceId);
    setVerifying(visits.current.open);
  };
  const verify = (sourceId: string, name: string, failure: SourceFailure, retry: () => void) => {
    if (!failure.url || !failure.site) return;
    const challenge = { url: failure.url, site: failure.site, retryable: true, error: null };
    visit(sourceId, verifyBrowserOptions(challenge, name, t("sourceBrowser.verifyTitle", { source: name })), retry);
  };
  const download = () => {
    if (chosen) setVisited((before) => forgetUnsaved(before, [chosen.sourceId]));
    void rpc("downloadMigrationTarget").catch(() => {});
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
  const source = sources.find((s) => s.sourceId === book.sourceId);
  const sourceIcon = iconFor(source);

  if (chosen) {
    const confirming = busy || pendingConfirm != null;
    const target = sources.find((s) => s.sourceId === chosen.sourceId);
    const preview = previewOf(migration, chosen);
    const failure = migration?.previewFailure ?? null;
    const downloading = Boolean(preview?.needsDownload && migration?.previewLoading);
    const reload = () => (preview?.needsDownload ? download() : loadPreview(chosen));
    // A new session or mirror may return different book URLs. Keep the query and other
    // sources, but let the reader choose from fresh results before spending a download.
    const refreshMatches = () => {
      back();
      searchAgain(chosen.sourceId);
    };
    const login = failure?.kind === "FAILED" && target?.web?.loginUrl ? sourceLoginOptions(target) : null;
    return (
      <ModalDialog
        title={t(chosen.sourceId === book.sourceId ? "migrate.toSame" : "migrate.to", { source: chosen.sourceName })}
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
          <Button
            variant="primary"
            size="lg"
            disabled={confirming || !preview || downloading || Boolean(failure) || (preview.needsDownload && offline)}
            onClick={preview?.needsDownload ? download : migrate}
          >
            {(confirming || downloading) && <Loader2 className="animate-spin" />}
            {t(preview?.needsDownload ? "migrate.download" : "migrate.action")}
          </Button>
        }
      >
        <MigrateComparison
          book={book}
          sourceName={sourceName}
          sourceIcon={sourceIcon}
          match={chosen}
          matchIcon={iconFor(target)}
          sourceIsBook={Boolean(source?.epub)}
          matchIsBook={Boolean(target?.epub)}
          preview={preview}
          failure={failure}
          coverBaseUrl={coverBaseUrl}
          hiddenShelf={state.categories.some((c) => c.id === book.categoryId && c.isHidden)}
          options={options}
          verifying={verifying.includes(chosen.sourceId)}
          visited={visited[chosen.sourceId]}
          offline={offline}
          onOptions={setOptions}
          onVerify={() => verify(chosen.sourceId, chosen.sourceName, failure!, reload)}
          onSignIn={login ? () => visit(chosen.sourceId, login, refreshMatches) : undefined}
          onSettings={target?.configurable ? () => openSettings(chosen.sourceId) : undefined}
          onRetry={reload}
          onSearchAgain={refreshMatches}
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
          optional={migration?.optional ?? []}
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
            verifying={verifying}
            visited={visited}
            offline={offline}
            onToggle={() => setSourcesOpen((open) => !open)}
            onVerify={(result) => verify(result.sourceId, result.name, result.failure!, () => searchAgain(result.sourceId))}
            onRetry={searchAgain}
            onSettings={openSettings}
          />
        ) : undefined
      }
    >
      <MigrateMatches
        migration={migration}
        picked={picked}
        sources={sources}
        language={book.novel.lang}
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
