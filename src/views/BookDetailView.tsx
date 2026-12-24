import { useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { useVirtualizer } from "@tanstack/react-virtual";
import { open as openFileDialog, save } from "@tauri-apps/plugin-dialog";
import {
  ArrowLeft,
  ArrowUp,
  Check,
  CheckSquare,
  ChevronDown,
  Clock,
  Download,
  Eye,
  EyeOff,
  Globe,
  Loader2,
  Lock,
  MoreHorizontal,
  RefreshCw,
  Square,
  Star,
  X,
} from "lucide-react";
import type { Chapter, ReaderState } from "../api/types";
import { coverUrl, openExternalUrl, rpc } from "../api/client";
import { novelStatusLabel, uniqueGenres } from "../utils/novelMeta";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { useI18n, type MessageKey } from "../i18n";
import { renderRichText } from "../utils/safeHtml";
import { HeaderBar } from "../components/HeaderBar";
import { SearchPill } from "../components/SearchPill";
import { SortTrigger } from "../components/SortTrigger";
import { NewChapterAlertsButton } from "../components/NewChapterAlertsButton";
import { ConfirmDialog } from "../components/ConfirmDialog";
import { ModalDialog } from "../components/ModalDialog";
import { CoverImage } from "../components/CoverImage";
import { ImageLightbox } from "../components/ImageLightbox";
import { MigrateModal } from "../components/MigrateModal";
import { NovelUpdatesSection } from "../components/NovelUpdatesSection";
import { ShareNovelModal } from "../components/ShareNovelModal";
import { OptionSelect } from "../components/OptionSelect";
import { PointerMenu } from "../components/PointerMenu";
import { pageColumn, pageScroll, textAction, textField } from "../components/page";
import { useToast } from "../components/Toast";
import { onSourceBrowserClosed, openSourceBrowser, sourceLoginOptions } from "../api/sourceBrowser";
import { nextChapterSort, splitChapterSort, type ChapterSortField, type SortDirection } from "../utils/chapterSort";
import { sourcePage, sourceSites } from "../utils/sourcePage";
import { chapterFailureAction, chapterListEmpty, shouldListChapters, shouldRetryAfterBrowser, type ChapterListEmpty } from "../utils/chapterListing";
import { bookFileAction, bookFileStatus, bookFileStatusKey, bookLockerFile, type BookFileStatus } from "../utils/bookLocker";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { IconButton } from "@/components/ui/icon-button";
import { ToggleGroup, ToggleGroupItem } from "@/components/ui/toggle-group";
import { Popover, PopoverAnchor, PopoverClose, PopoverContent, PopoverTrigger } from "@/components/ui/popover";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { cn } from "@/lib/utils";

const CHAPTER_SORT_FIELDS: Record<ChapterSortField, MessageKey> = {
  NUMBER: "detail.sortNumber",
  DATE: "detail.sortDate",
};

const STATUS_OPTIONS: { value: string; label: MessageKey }[] = [
  { value: "ONGOING", label: "status.ongoing" },
  { value: "COMPLETED", label: "status.completed" },
  { value: "ON_HIATUS", label: "status.onHiatus" },
  { value: "CANCELLED", label: "status.cancelled" },
  { value: "UNKNOWN", label: "status.unknown" },
];

/** Genres shown before "+N more". */
const GENRE_LIMIT = 8;
const heroCover = "h-[201px] w-[134px] shrink-0 overflow-hidden rounded-surface bg-surface";

/** Open overlays (menus, popovers, dialogs) handle Escape themselves. */
const OVERLAY_SELECTOR = '[role="dialog"], [role="alertdialog"], [role="menu"], [role="listbox"]';

type ChapterFilter = "ALL" | "UNREAD" | "DOWNLOADED" | "LOCKED";

export function BookDetailView({
  state,
  coverBaseUrl,
}: {
  state: ReaderState;
  coverBaseUrl: string | null;
}) {
  const book = state.book;
  const { t, lang } = useI18n();
  const { showToast } = useToast();
  const [desktopPrefs] = useDesktopPrefs();
  const chapterDate = useMemo(
    () => new Intl.DateTimeFormat(lang, { month: "short", day: "numeric", year: "numeric" }),
    [lang],
  );
  const chapterNumberFormat = useMemo(() => new Intl.NumberFormat(lang, { maximumFractionDigits: 2 }), [lang]);
  const [chapterQuery, setChapterQuery] = useState("");
  const [chapterFilter, setChapterFilter] = useState<ChapterFilter>("ALL");
  const [selectMode, setSelectMode] = useState(false);
  const [selectedUrls, setSelectedUrls] = useState<Set<string>>(() => new Set());
  const [lastSelectedIdx, setLastSelectedIdx] = useState<number | null>(null);
  const [showJumpPopover, setShowJumpPopover] = useState(false);
  const [jumpInput, setJumpInput] = useState("");
  const [expandedDesc, setExpandedDesc] = useState(false);
  const [descClamped, setDescClamped] = useState(false);
  const [showAllGenres, setShowAllGenres] = useState(false);
  const [showCoverLightbox, setShowCoverLightbox] = useState(false);
  const [showScrollTop, setShowScrollTop] = useState(false);
  const [titleHidden, setTitleHidden] = useState(false);
  const [showEditModal, setShowEditModal] = useState(false);
  const [showMigrateModal, setShowMigrateModal] = useState(false);
  const [showShareCard, setShowShareCard] = useState(false);
  const [confirmCloudDelete, setConfirmCloudDelete] = useState(false);
  const [chapterMenu, setChapterMenu] = useState<{
    x: number;
    y: number;
    chapter: Chapter;
    indexInReadingOrder: number;
  } | null>(null);
  const [confirmDeleteUrls, setConfirmDeleteUrls] = useState<string[] | null>(null);
  const [confirmResetOverrides, setConfirmResetOverrides] = useState(false);
  // Set while the chapter menu hands focus to the jump-to-number field instead of back to its trigger.
  const jumpFromMenu = useRef(false);
  const descRef = useRef<HTMLDivElement>(null);

  // Edit metadata form state
  const [editTitle, setEditTitle] = useState("");
  const [editAuthor, setEditAuthor] = useState("");
  const [editStatus, setEditStatus] = useState("");
  const [editGenres, setEditGenres] = useState("");
  const [editDesc, setEditDesc] = useState("");
  const [editCover, setEditCover] = useState("");
  // Saving while a picked file is still being read would write the previous cover back.
  const [readingCoverFile, setReadingCoverFile] = useState(false);
  // A picked file is saved by the engine at once, so Cancel puts back the cover the editor opened with.
  const [coverAtOpen, setCoverAtOpen] = useState<string | null>(null);
  // Set when a file pick succeeds: its state event can arrive after the RPC resolves, so book may not show it yet.
  const [coverPicked, setCoverPicked] = useState(false);

  // Reset per-book local UI state when switching to a different novel.
  const bookIdentity = book ? `${book.sourceId}:${book.novelUrl}` : "";
  useEffect(() => {
    setChapterQuery("");
    setChapterFilter("ALL");
    setSelectMode(false);
    setSelectedUrls(new Set());
    setLastSelectedIdx(null);
    setShowJumpPopover(false);
    setJumpInput("");
    setExpandedDesc(false);
    setShowMigrateModal(false);
    setShowShareCard(false);
  }, [bookIdentity]);

  // Reset shift-range anchor whenever the visible chapter list order or membership changes.
  useEffect(() => {
    setLastSelectedIdx(null);
  }, [chapterFilter, chapterQuery, book?.chapterSortOrder, book?.totalChapters]);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== "Escape") return;
      // Let active modals, menus and popovers handle Escape first.
      if (showEditModal || showMigrateModal || showShareCard || confirmDeleteUrls || confirmResetOverrides || showCoverLightbox) return;
      if (document.querySelector(OVERLAY_SELECTOR)) return;
      if (selectMode) {
        e.preventDefault();
        e.stopPropagation();
        setSelectMode(false);
        setSelectedUrls(new Set());
        setLastSelectedIdx(null);
      }
    };
    window.addEventListener("keydown", onKey, true);
    return () => {
      window.removeEventListener("keydown", onKey, true);
    };
  }, [
    selectMode,
    showEditModal,
    showMigrateModal,
    showShareCard,
    confirmDeleteUrls,
    confirmResetOverrides,
    showCoverLightbox,
  ]);

  const orderedChapters = useMemo(() => book?.chapters ?? [], [book?.chapters]);
  // Reading-order position by url; a per-row findIndex was quadratic on long novels.
  const readingIndex = useMemo(
    () => new Map(orderedChapters.map((c, i) => [c.url, i] as const)),
    [orderedChapters],
  );

  const displayedChapters = useMemo(() => {
    const sort = book?.chapterSortOrder ?? "NUMBER_ASC";
    let list = [...orderedChapters];
    switch (sort) {
      case "NUMBER_DESC":
        list.reverse();
        break;
      case "DATE_ASC":
        list.sort((a, b) => a.uploadDate - b.uploadDate);
        break;
      case "DATE_DESC":
        list.sort((a, b) => b.uploadDate - a.uploadDate);
        break;
      case "NUMBER_ASC":
      default:
        break;
    }
    if (chapterFilter === "UNREAD") {
      list = list.filter((c) => !c.read && !c.locked);
    } else if (chapterFilter === "DOWNLOADED") {
      list = list.filter((c) => Boolean(c.downloaded));
    } else if (chapterFilter === "LOCKED") {
      list = list.filter((c) => c.locked);
    }
    const q = chapterQuery.trim().toLowerCase();
    return q ? list.filter((c) => c.name.toLowerCase().includes(q)) : list;
  }, [orderedChapters, book?.chapterSortOrder, chapterFilter, chapterQuery]);

  // Only the rows on screen are mounted; thousands of chapters stay cheap to open and update.
  const scrollRef = useRef<HTMLDivElement>(null);
  const listRef = useRef<HTMLDivElement>(null);
  const [listOffset, setListOffset] = useState(0);
  useLayoutEffect(() => {
    const list = listRef.current;
    const scroller = scrollRef.current;
    if (!list || !scroller) return;
    // Distance from the top of the scroll content, independent of positioned wrappers.
    const offset = Math.round(
      list.getBoundingClientRect().top - scroller.getBoundingClientRect().top + scroller.scrollTop,
    );
    if (offset !== listOffset) setListOffset(offset);
  });
  const virtualizer = useVirtualizer({
    count: displayedChapters.length,
    getScrollElement: () => scrollRef.current,
    estimateSize: () => CHAPTER_ROW_HEIGHT,
    overscan: 12,
    scrollMargin: listOffset,
    getItemKey: (index) => displayedChapters[index]?.url ?? index,
  });

  // "Read more" only when the three-line clamp actually hides text.
  const description = book?.novel.description ?? "";
  useLayoutEffect(() => {
    const el = descRef.current;
    if (!el || expandedDesc) return;
    const clamped = el.scrollHeight > el.clientHeight + 1;
    if (clamped !== descClamped) setDescClamped(clamped);
  });

  // A cover chosen from a file is read and saved by the engine; mirror it into the open editor.
  const savedCover = book?.overrides.customCoverUrl;
  useEffect(() => {
    if (showEditModal && savedCover?.startsWith("data:")) setEditCover(savedCover);
  }, [savedCover, showEditModal]);

  // A novel from another device arrives with no chapters: its first list is fetched when it opens.
  // An ask that fails before the engine answers offers Load chapters instead of waiting on nothing.
  const [listAskFailed, setListAskFailed] = useState<string | null>(null);
  // An imported book's original file in the account's Book Locker, while someone is signed in.
  const locker = state.cloud?.email ? state.cloud.bookLocker : undefined;
  const lockerFile = book && book.sourceId === "0" && locker ? bookLockerFile(locker, book.novelUrl) : null;
  const lockerStatus = locker && lockerFile ? bookFileStatus(locker, lockerFile) : null;
  const lockerAction = lockerStatus && lockerFile ? bookFileAction(lockerStatus, lockerFile) : null;
  const bookFileRequest = (method: "bookLockerDownload" | "bookLockerDelete" | "bookLockerUploadAgain") => {
    if (!book) return;
    rpc(method, { novelUrl: book.novelUrl }).catch((err) => showToast(String(err), "error"));
  };
  const listInput = book && {
    sourceId: book.sourceId,
    totalChapters: book.totalChapters,
    installedSource: state.sources.find((s) => s.sourceId === book.sourceId)?.name ?? null,
    offline: state.offline,
    listing: book.chapterListing,
    askFailed: listAskFailed === bookIdentity,
    bookFile: lockerStatus && lockerFile ? { status: lockerStatus, inCloud: lockerFile.inCloud, local: lockerFile.local } : null,
  };
  const listEmpty = listInput ? chapterListEmpty(listInput) : null;
  const askForList = listInput ? shouldListChapters(listInput) : false;
  const askForChapters = (retry: boolean) => {
    if (!book) return;
    const identity = bookIdentity;
    setListAskFailed(null);
    rpc("listChapters", { sourceId: book.sourceId, novelUrl: book.novelUrl, retry }).catch(() => setListAskFailed(identity));
  };
  useEffect(() => {
    if (askForList) askForChapters(false);
    // The engine ignores a repeated ask; the dependencies only keep from sending one on every state change.
  }, [askForList, bookIdentity]);
  // A failed list's Sign in or Open in browser window asks for the list again once that window saved and closed,
  // while the same novel is still open.
  const retryAfterBrowser = useRef<string | null>(null);
  const latestRetry = useRef({ identity: bookIdentity, ask: askForChapters });
  latestRetry.current = { identity: bookIdentity, ask: askForChapters };
  useEffect(
    () =>
      onSourceBrowserClosed((event) => {
        if (!event.closed) return;
        const pending = retryAfterBrowser.current;
        retryAfterBrowser.current = null;
        if (shouldRetryAfterBrowser(event, pending, latestRetry.current.identity)) latestRetry.current.ask(true);
      }),
    [],
  );

  if (!book) return null;

  // Sources often repeat genres, sometimes with different casing.
  const genres = uniqueGenres(book.novel.genres);
  const sourceInfo = state.sources.find((s) => s.sourceId === book.sourceId);
  const isLocal = book.sourceId === "0";
  const syncedSourceName = book.chapterListing?.sourceName;
  const sourceName = isLocal
    ? (book.novelUrl.startsWith("txt:") ? "TXT" : "EPUB")
    : sourceInfo?.name ?? (syncedSourceName ? t("detail.sourceNotInstalled", { source: syncedSourceName }) : t("detail.sourceUninstalled"));
  const cover = coverUrl(coverBaseUrl, book.novel.thumbnailUrl);
  const resumeChapter = orderedChapters.find((c) => c.url === book.resumeChapterUrl && !c.locked);
  const startChapter =
    resumeChapter ??
    orderedChapters.find((c) => !c.locked && !c.read) ??
    orderedChapters.find((c) => !c.locked);
  const canReadTarget =
    startChapter != null && (!state.offline || Boolean(startChapter.downloaded));
  const continuing = book.readCount > 0 || Boolean(resumeChapter);
  const readLabel = !continuing
    ? t("detail.startReading")
    : startChapter && startChapter.chapterNumber > 0
      ? t("detail.continueChapter", { number: chapterNumberFormat.format(startChapter.chapterNumber) })
      : t("detail.continueReading");
  const webPage = isLocal ? null : sourcePage(book.webUrl, sourceInfo, book.novel.title);
  const webWindow = webPage?.browser;
  const openWebWindow = () => {
    if (webWindow) openSourceBrowser(webWindow).catch((err) => showToast(String(err), "error"));
  };
  const failureAction = chapterFailureAction(listEmpty, sourceInfo, book.webUrl);
  const failureWeb = sourceInfo?.web;
  const openFailureBrowser = () => {
    if (!failureAction || !sourceInfo || !failureWeb) return;
    const options =
      failureAction.kind === "signIn"
        ? sourceLoginOptions(sourceInfo)
        : { url: failureAction.url, title: book.novel.title, sites: sourceSites(failureWeb), purpose: "browse" as const, label: sourceInfo.name };
    if (!options) return;
    retryAfterBrowser.current = bookIdentity;
    openSourceBrowser(options).catch((err) => {
      retryAfterBrowser.current = null;
      showToast(String(err), "error");
    });
  };
  const canMigrate = !isLocal && state.sources.some((s) => s.sourceId !== book.sourceId);
  const refreshing = state.busy || Boolean(book.chapterListing?.loading);

  const openEditModal = () => {
    setEditTitle(book.overrides.title ?? "");
    setEditAuthor(book.overrides.author ?? "");
    setEditStatus(book.overrides.status ?? "");
    setEditGenres(book.overrides.genres?.join(", ") ?? "");
    setEditDesc(book.overrides.description ?? "");
    setEditCover(book.overrides.customCoverUrl ?? "");
    setCoverAtOpen(book.overrides.customCoverUrl ?? null);
    setCoverPicked(false);
    setShowEditModal(true);
  };

  const cancelEdit = () => {
    // Closing mid-read would let the pick land after the restore.
    if (readingCoverFile) return;
    setShowEditModal(false);
    if (!coverPicked && (book.overrides.customCoverUrl ?? null) === coverAtOpen) return;
    void rpc("setBookOverrides", {
      sourceId: book.sourceId,
      novelUrl: book.novelUrl,
      overrides: { ...book.overrides, customCoverUrl: coverAtOpen },
    }).catch(() => {});
  };

  const chooseCoverFile = async () => {
    const path = await openFileDialog({
      title: t("detail.chooseCover"),
      multiple: false,
      directory: false,
      filters: [{ name: t("detail.images"), extensions: ["jpg", "jpeg", "png", "gif"] }],
    });
    if (typeof path !== "string") return;
    setReadingCoverFile(true);
    try {
      await rpc("setCustomCoverFromFile", { sourceId: book.sourceId, novelUrl: book.novelUrl, path });
      setCoverPicked(true);
    } catch {
      // The RPC layer already reported the error.
    } finally {
      setReadingCoverFile(false);
    }
  };

  const saveOverrides = () => {
    const parsedGenres = editGenres.trim()
      ? editGenres
          .split(",")
          .map((g) => g.trim())
          .filter(Boolean)
      : null;
    rpc("setBookOverrides", {
      sourceId: book.sourceId,
      novelUrl: book.novelUrl,
      overrides: {
        title: editTitle.trim() || null,
        author: editAuthor.trim() || null,
        status: editStatus || null,
        genres: parsedGenres,
        description: editDesc.trim() || null,
        customCoverUrl: editCover.trim() || null,
      },
    });
    setShowEditModal(false);
  };

  const resetOverrides = () => {
    rpc("setBookOverrides", {
      sourceId: book.sourceId,
      novelUrl: book.novelUrl,
      overrides: {},
    });
    setShowEditModal(false);
  };

  const exportEpub = async () => {
    const title = book.novel.title.replace(/[<>:"/\\|?*]/g, "").trim().slice(0, 100) || "Grimoire book";
    const path = await save({ defaultPath: `${title}.epub`, filters: [{ name: "EPUB", extensions: ["epub"] }] });
    if (path) await rpc("exportEpub", { path });
  };

  const copyNovelUrl = (url: string) => {
    void navigator.clipboard
      .writeText(url)
      .then(() => showToast(t("detail.copiedUrl"), "success"))
      .catch(() => showToast(t("detail.copyFailed"), "error"));
  };

  const jumpToCurrent = () => {
    const idx = displayedChapters.findIndex((c) => c.url === book.resumeChapterUrl);
    if (idx >= 0) {
      virtualizer.scrollToIndex(idx, { align: "center" });
    } else {
      showToast(t("detail.clearFilterToLocate"), "info");
    }
  };

  const jumpToNumber = () => {
    const num = Number(jumpInput.trim());
    if (!Number.isFinite(num) || num <= 0) return;
    // Match exact chapter number (including decimals like 1.5); fall back to 1-based position for integers.
    let idx = displayedChapters.findIndex((c) => Math.abs(c.chapterNumber - num) < 1e-6);
    if (idx < 0 && Number.isInteger(num)) {
      const readingTarget = orderedChapters[num - 1];
      if (readingTarget) {
        idx = displayedChapters.findIndex((c) => c.url === readingTarget.url);
      }
    }
    if (idx >= 0) {
      virtualizer.scrollToIndex(idx, { align: "center" });
      setShowJumpPopover(false);
      setJumpInput("");
    } else {
      const hasFilter = chapterFilter !== "ALL" || chapterQuery.trim().length > 0;
      showToast(
        hasFilter
          ? t("detail.chapterHidden", { number: num })
          : t("detail.chapterNotFound", { number: num }),
        "info",
      );
    }
  };

  const finishSelection = () => {
    setSelectMode(false);
    setSelectedUrls(new Set());
    setLastSelectedIdx(null);
  };

  const { field: sortField, direction: sortDirection } = splitChapterSort(book.chapterSortOrder);
  const changeChapterSort = (change: Parameters<typeof nextChapterSort>[1]) => {
    const sort = nextChapterSort(book.chapterSortOrder, change);
    if (sort) {
      void rpc("setBookChapterSort", { sourceId: book.sourceId, novelUrl: book.novelUrl, sort }).catch(() => {});
    }
  };
  const unreadReadableUrls = orderedChapters
    .filter((c) => !c.locked && !c.read)
    .map((c) => c.url);
  const undownloadedUnreadUrls = orderedChapters
    .filter((c) => !c.locked && !c.read && !c.downloaded)
    .map((c) => c.url);
  const allReadableUrls = orderedChapters.filter((c) => !c.locked).map((c) => c.url);
  const allDownloadedUrls = orderedChapters.filter((c) => c.downloaded).map((c) => c.url);
  const canDownload = !state.offline && Boolean(sourceInfo) && !state.busy;

  // The chapters the selection bar acts on, in reading order.
  const selectedChapters = selectMode ? orderedChapters.filter((c) => selectedUrls.has(c.url) && !c.locked) : [];
  const selectedReadable = selectedChapters.map((c) => c.url);
  const selectedDownloadable = selectedChapters.filter((c) => !c.downloaded).map((c) => c.url);
  const selectedDownloaded = selectedChapters.filter((c) => Boolean(c.downloaded)).map((c) => c.url);

  const filters = [
    ["ALL", t("detail.filterAll"), book.totalChapters],
    ["UNREAD", t("detail.filterUnread"), book.unreadCount],
    ["DOWNLOADED", t("detail.filterDownloaded"), book.downloadedCount],
    ...(book.lockedCount > 0 ? [["LOCKED", t("detail.filterLocked"), book.lockedCount] as const] : []),
  ] as readonly (readonly [ChapterFilter, string, number])[];

  return (
    <div className="relative flex h-full flex-col">
      <HeaderBar
        title={
          <>
            <IconButton label={t("common.back")} onClick={() => rpc("back")}>
              <ArrowLeft className="size-4 rtl:-scale-x-100" />
            </IconButton>
            {/* The page's own title is just below; this one takes over once it scrolls away. */}
            <span
              aria-hidden
              className={cn("truncate text-title font-semibold transition-opacity", titleHidden ? "opacity-100" : "opacity-0")}
            >
              {book.novel.title}
            </span>
          </>
        }
        actions={
          !isLocal && (
            <>
              {webWindow && (
                <IconButton label={t("detail.openInBrowserWindow")} disabled={state.offline} onClick={openWebWindow}>
                  <Globe />
                </IconButton>
              )}
              <IconButton
                label={
                  state.offline
                    ? t("detail.goOnlineToRefresh")
                    : !sourceInfo
                      ? t("detail.sourceUninstalled")
                      : t("detail.refreshFromSource")
                }
                disabled={state.offline || !sourceInfo || refreshing}
                onClick={() => rpc("refreshBook")}
              >
                <RefreshCw className={refreshing ? "animate-spin" : undefined} />
              </IconButton>
            </>
          )
        }
        overflow={
          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <Button variant="ghost" size="icon" aria-label={t("detail.moreActions")}>
                <MoreHorizontal className="size-4" />
              </Button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="end" className="w-60">
              <DropdownMenuItem onSelect={openEditModal}>
                {t("detail.editMetadataCover")}
              </DropdownMenuItem>
              {book.downloadedCount > 0 && (
                <DropdownMenuItem disabled={state.busy} onSelect={() => void exportEpub()}>
                  {t("detail.exportEpub")}
                </DropdownMenuItem>
              )}
              {canMigrate && (
                <DropdownMenuItem disabled={state.offline} onSelect={() => setShowMigrateModal(true)}>
                  {state.offline ? t("detail.goOnlineToMigrate") : t("detail.migrateToAnother")}
                </DropdownMenuItem>
              )}
              <DropdownMenuItem onSelect={() => setShowShareCard(true)}>
                {t("detail.shareCard")}
              </DropdownMenuItem>
              {lockerFile?.inCloud && lockerFile.local && (
                <>
                  <DropdownMenuSeparator />
                  <DropdownMenuItem
                    variant="destructive"
                    disabled={state.offline || Boolean(lockerFile.transfer)}
                    onSelect={() => setConfirmCloudDelete(true)}
                  >
                    {t("bookLocker.delete")}
                  </DropdownMenuItem>
                </>
              )}
              {webPage && (
                <>
                  <DropdownMenuSeparator />
                  {webWindow && (
                    <DropdownMenuItem disabled={state.offline} onSelect={openWebWindow}>
                      {t("detail.openInBrowserWindow")}
                    </DropdownMenuItem>
                  )}
                  <DropdownMenuItem onSelect={() => void openExternalUrl(webPage.url).catch(() => {})}>
                    {t("common.openInBrowser")}
                  </DropdownMenuItem>
                  <DropdownMenuItem onSelect={() => copyNovelUrl(webPage.url)}>
                    {t("detail.copySourceUrl")}
                  </DropdownMenuItem>
                </>
              )}
            </DropdownMenuContent>
          </DropdownMenu>
        }
      />

      <div
        ref={scrollRef}
        onScroll={(e) => {
          const top = e.currentTarget.scrollTop;
          if (top > 480 !== showScrollTop) setShowScrollTop(top > 480);
          if (top > 48 !== titleHidden) setTitleHidden(top > 48);
        }}
        className={cn("relative", pageScroll)}
      >
        <div className={pageColumn}>
          {state.exportNotice && <p role="status" className="mb-4 text-body text-muted-foreground">{state.exportNotice}</p>}
          {/* Hero: cover, title, metadata, actions */}
          <div className="flex flex-col gap-6 sm:flex-row">
            {cover ? (
              <button
                type="button"
                onClick={() => setShowCoverLightbox(true)}
                aria-label={t("detail.viewFullCover")}
                className={cn(heroCover, "cursor-zoom-in")}
              >
                <CoverImage src={cover} alt="" iconClassName="h-8 w-8 opacity-40" loading="eager" />
              </button>
            ) : (
              <div aria-hidden className={heroCover}>
                <CoverImage src={null} alt="" iconClassName="h-8 w-8 opacity-40" />
              </div>
            )}

            <div className="flex min-w-0 flex-1 flex-col">
              <h1 className="select-text text-display font-semibold tracking-[-0.015em] text-foreground">
                {book.novel.title}
              </h1>

              {book.novel.author && (
                <div className="mt-1 text-body text-muted-foreground select-text">{book.novel.author}</div>
              )}
              <div className="mt-1 flex flex-wrap items-center gap-x-4 gap-y-1 text-body text-muted-foreground">
                <span>{novelStatusLabel(book.novel.status) ?? t("status.unknown")}</span>
                {isLocal || sourceInfo ? <span>{sourceName}</span> : <Badge variant="warn">{sourceName}</Badge>}
              </div>

              {lockerStatus && lockerFile && listEmpty?.kind !== "cloudFile" && listEmpty?.kind !== "keptFile" && (
                <BookFileLine
                  status={lockerStatus}
                  action={lockerAction}
                  offline={state.offline}
                  onAction={() => {
                    // Deleting again asks first, as Delete from cloud in the menu does.
                    if (lockerAction === "delete") setConfirmCloudDelete(true);
                    else bookFileRequest(lockerAction === "download" ? "bookLockerDownload" : "bookLockerUploadAgain");
                  }}
                />
              )}

              {genres.length > 0 && (
                <div className="mt-2 flex flex-wrap items-baseline gap-x-3 gap-y-0.5 text-meta text-muted-foreground">
                  {(showAllGenres ? genres : genres.slice(0, GENRE_LIMIT)).map((genre) => (
                    <span key={genre}>{genre}</span>
                  ))}
                  {genres.length > GENRE_LIMIT && (
                    <button
                      type="button"
                      onClick={() => setShowAllGenres((v) => !v)}
                      className="font-medium text-accent hover:underline"
                    >
                      {showAllGenres ? t("detail.showLess") : t("detail.moreGenres", { count: genres.length - GENRE_LIMIT })}
                    </button>
                  )}
                </div>
              )}

              {/* One primary action, then the library, alerts and rating controls */}
              <div className="mt-auto flex flex-wrap items-center gap-2 pt-4">
                {startChapter && (
                  <Button
                    variant="primary"
                    size="lg"
                    disabled={!canReadTarget}
                    onClick={() => rpc("read", { chapterUrl: startChapter.url })}
                  >
                    {readLabel}
                  </Button>
                )}

                {book.favorite ? (
                  <DropdownMenu>
                    <DropdownMenuTrigger asChild>
                      <Button size="lg">
                        {t("detail.inLibrary")}
                        <ChevronDown className="text-muted-foreground" />
                      </Button>
                    </DropdownMenuTrigger>
                    <DropdownMenuContent align="start" className="w-56">
                      {state.categories.length > 0 && (
                        <>
                          <DropdownMenuLabel>{t("detail.category")}</DropdownMenuLabel>
                          <DropdownMenuRadioGroup
                            value={book.categoryId == null ? "" : String(book.categoryId)}
                            onValueChange={(value) =>
                              rpc("setBookCategory", {
                                sourceId: book.sourceId,
                                novelUrl: book.novelUrl,
                                categoryId: value === "" ? null : Number(value),
                              })
                            }
                          >
                            <DropdownMenuRadioItem value="">{t("detail.uncategorized")}</DropdownMenuRadioItem>
                            {state.categories.map((cat) => (
                              <DropdownMenuRadioItem key={cat.id} value={String(cat.id)}>
                                <span className="truncate">{cat.name}</span>
                              </DropdownMenuRadioItem>
                            ))}
                          </DropdownMenuRadioGroup>
                          <DropdownMenuSeparator />
                        </>
                      )}
                      <DropdownMenuItem variant="destructive" onSelect={() => rpc("favorite")}>
                        {t("library.removeFromLibrary")}
                      </DropdownMenuItem>
                    </DropdownMenuContent>
                  </DropdownMenu>
                ) : (
                  <Button size="lg" onClick={() => rpc("favorite")}>
                    {t("detail.addToLibrary")}
                  </Button>
                )}

                {book.favorite && !isLocal && <NewChapterAlertsButton book={book} />}

                <Popover>
                  <PopoverTrigger asChild>
                    <Button size="lg">
                      <Star className={book.userRating != null ? "fill-current text-gold" : undefined} />
                      {book.userRating != null ? t("detail.ratingOutOf", { rating: book.userRating }) : t("detail.rate")}
                    </Button>
                  </PopoverTrigger>
                  <PopoverContent align="start" className="w-[236px]">
                    <div className="flex items-center justify-between text-meta font-semibold">
                      <span>{t("detail.yourRating")}</span>
                      {book.userRating != null && (
                        <PopoverClose
                          onClick={() =>
                            rpc("setBookRating", { sourceId: book.sourceId, novelUrl: book.novelUrl, rating: null })
                          }
                          className="font-medium text-muted-foreground hover:text-foreground"
                        >
                          {t("common.clear")}
                        </PopoverClose>
                      )}
                    </div>
                    <div className="mt-2 grid grid-cols-5 gap-1.5">
                      {[1, 2, 3, 4, 5, 6, 7, 8, 9, 10].map((score) => (
                        <PopoverClose
                          key={score}
                          aria-pressed={book.userRating === score}
                          onClick={() =>
                            rpc("setBookRating", { sourceId: book.sourceId, novelUrl: book.novelUrl, rating: score })
                          }
                          className={cn(
                            "h-8 rounded-control text-meta font-medium tabular-nums transition-colors",
                            book.userRating === score
                              ? "bg-gold-soft text-gold"
                              : "bg-highlight hover:bg-selected",
                          )}
                        >
                          {score}
                        </PopoverClose>
                      ))}
                    </div>
                  </PopoverContent>
                </Popover>
              </div>
            </div>
          </div>

          {/* Description */}
          {description && (
            <div className="mt-5">
              <div
                ref={descRef}
                className={cn(
                  "select-text text-body text-muted-foreground",
                  // Collapsed, a blank line between paragraphs would use up one of the three.
                  expandedDesc ? "whitespace-pre-line" : "line-clamp-3",
                )}
              >
                {renderRichText(description)}
              </div>
              {(descClamped || expandedDesc) && (
                <button
                  type="button"
                  aria-expanded={expandedDesc}
                  onClick={() => setExpandedDesc((v) => !v)}
                  className={cn("mt-1", textAction)}
                >
                  {expandedDesc ? t("detail.showLess") : t("detail.readMore")}
                </button>
              )}
            </div>
          )}

          {desktopPrefs.showNovelUpdates && (
            <NovelUpdatesSection state={state} book={book} coverBaseUrl={coverBaseUrl} />
          )}

          {/* Chapters: one toolbar row, or the selection bar in its place */}
          <section aria-labelledby="chapters-title" className="mt-6">
            {selectMode ? (
              <div
                role="region"
                aria-label={t("detail.selectionRegion")}
                className="flex min-h-11 flex-wrap items-center gap-1 rounded-control bg-accent-soft px-1.5 py-1.5"
              >
                <IconButton size="sm" label={t("detail.exitSelection")} onClick={finishSelection}>
                  <X />
                </IconButton>
                <span className="px-1 text-meta font-semibold tabular-nums">
                  {t("common.selectedCount", { count: selectedReadable.length })}
                </span>
                <Button
                  size="sm"
                  variant="ghost"
                  onClick={() => setSelectedUrls(new Set(displayedChapters.filter((c) => !c.locked).map((c) => c.url)))}
                >
                  {t("common.selectAll")}
                </Button>
                {lastSelectedIdx != null && lastSelectedIdx < displayedChapters.length && (
                  <>
                    <Button
                      size="sm"
                      variant="ghost"
                      onClick={() => {
                        setSelectedUrls((prev) => {
                          const next = new Set(prev);
                          for (let i = 0; i <= lastSelectedIdx; i++) {
                            if (!displayedChapters[i].locked) next.add(displayedChapters[i].url);
                          }
                          return next;
                        });
                      }}
                    >
                      {t("detail.selectAbove")}
                    </Button>
                    <Button
                      size="sm"
                      variant="ghost"
                      onClick={() => {
                        setSelectedUrls((prev) => {
                          const next = new Set(prev);
                          for (let i = lastSelectedIdx; i < displayedChapters.length; i++) {
                            if (!displayedChapters[i].locked) next.add(displayedChapters[i].url);
                          }
                          return next;
                        });
                      }}
                    >
                      {t("detail.selectBelow")}
                    </Button>
                  </>
                )}
                <div className="ms-auto flex flex-wrap items-center gap-1">
                  {!isLocal && (
                    <Button
                      size="sm"
                      variant="ghost"
                      disabled={!canDownload || selectedDownloadable.length === 0}
                      onClick={() => {
                        const urls = selectedDownloadable;
                        void rpc("downloadChapters", { chapterUrls: urls })
                          .then(() => {
                            showToast(t("detail.queuedChapters", { count: urls.length }), "success");
                            finishSelection();
                          })
                          .catch(() => {});
                      }}
                    >
                      {t("detail.downloadCount", { count: selectedDownloadable.length })}
                    </Button>
                  )}
                  <Button
                    size="sm"
                    variant="ghost"
                    disabled={state.busy || selectedReadable.length === 0}
                    onClick={() => {
                      void rpc("markChaptersRead", { chapterUrls: selectedReadable, read: true });
                      finishSelection();
                    }}
                  >
                    {t("detail.markRead")}
                  </Button>
                  <Button
                    size="sm"
                    variant="ghost"
                    disabled={state.busy || selectedReadable.length === 0}
                    onClick={() => {
                      void rpc("markChaptersRead", { chapterUrls: selectedReadable, read: false });
                      finishSelection();
                    }}
                  >
                    {t("detail.markUnread")}
                  </Button>
                  {!isLocal && selectedDownloaded.length > 0 && (
                    <Button
                      size="sm"
                      variant="ghost"
                      disabled={state.busy}
                      onClick={() => {
                        setConfirmDeleteUrls(selectedDownloaded);
                        finishSelection();
                      }}
                      className="text-destructive hover:bg-destructive-soft hover:text-destructive"
                    >
                      {t("detail.deleteCount", { count: selectedDownloaded.length })}
                    </Button>
                  )}
                </div>
              </div>
            ) : (
              <div className="flex min-h-11 flex-wrap items-center justify-end gap-2 pb-1">
                <h2 id="chapters-title" className="me-auto text-title font-semibold text-foreground">
                  {t("detail.chapters")}
                </h2>

                <ToggleGroup
                  type="single"
                  aria-label={t("detail.chapterFilter")}
                  value={chapterFilter}
                  onValueChange={(value) => value && setChapterFilter(value as ChapterFilter)}
                >
                  {filters.map(([id, label, count]) => (
                    <ToggleGroupItem key={id} value={id}>
                      {label}
                      <span className="text-faint tabular-nums">{count}</span>
                    </ToggleGroupItem>
                  ))}
                </ToggleGroup>

                <div className="flex items-center gap-2">
                  <SearchPill
                    value={chapterQuery}
                    onChange={setChapterQuery}
                    placeholder={t("detail.filterChapters")}
                    className="w-[160px]"
                  />

                  <DropdownMenu>
                    <DropdownMenuTrigger asChild>
                      <SortTrigger
                        label={t(CHAPTER_SORT_FIELDS[sortField])}
                        ascending={sortDirection === "ASC"}
                        aria-label={`${t("detail.sortChapters")}: ${t(CHAPTER_SORT_FIELDS[sortField])}, ${t(sortDirection === "ASC" ? "library.ascending" : "library.descending")}`}
                      />
                    </DropdownMenuTrigger>
                    <DropdownMenuContent align="end" className="w-52">
                      <DropdownMenuLabel>{t("detail.sortChapters")}</DropdownMenuLabel>
                      <DropdownMenuRadioGroup
                        value={sortField}
                        onValueChange={(field) => changeChapterSort({ field: field as ChapterSortField })}
                      >
                        {(Object.keys(CHAPTER_SORT_FIELDS) as ChapterSortField[]).map((field) => (
                          <DropdownMenuRadioItem key={field} value={field}>
                            {t(CHAPTER_SORT_FIELDS[field])}
                          </DropdownMenuRadioItem>
                        ))}
                      </DropdownMenuRadioGroup>
                      <DropdownMenuSeparator />
                      <DropdownMenuRadioGroup
                        value={sortDirection}
                        onValueChange={(direction) => changeChapterSort({ direction: direction as SortDirection })}
                      >
                        <DropdownMenuRadioItem value="ASC">{t("library.ascending")}</DropdownMenuRadioItem>
                        <DropdownMenuRadioItem value="DESC">{t("library.descending")}</DropdownMenuRadioItem>
                      </DropdownMenuRadioGroup>
                    </DropdownMenuContent>
                  </DropdownMenu>

                  <Popover open={showJumpPopover} onOpenChange={setShowJumpPopover}>
                    <DropdownMenu>
                      <PopoverAnchor asChild>
                        <DropdownMenuTrigger asChild>
                          <Button variant="ghost" size="icon" aria-label={t("detail.bulkActions")}>
                            <MoreHorizontal className="size-4" />
                          </Button>
                        </DropdownMenuTrigger>
                      </PopoverAnchor>
                      <DropdownMenuContent
                        align="end"
                        className="w-60"
                        onCloseAutoFocus={(e) => {
                          // The jump field takes focus instead of the menu button.
                          if (jumpFromMenu.current) {
                            e.preventDefault();
                            jumpFromMenu.current = false;
                          }
                        }}
                      >
                        {book.resumeChapterUrl && (
                          <DropdownMenuItem onSelect={jumpToCurrent}>
                            {t("detail.jumpToCurrent")}
                          </DropdownMenuItem>
                        )}
                        {book.totalChapters > 10 && (
                          <DropdownMenuItem
                            onSelect={() => {
                              jumpFromMenu.current = true;
                              setShowJumpPopover(true);
                            }}
                          >
                            {t("detail.jumpToNumber")}
                          </DropdownMenuItem>
                        )}
                        <DropdownMenuItem disabled={orderedChapters.length === 0} onSelect={() => setSelectMode(true)}>
                          {t("detail.selectMultiple")}
                        </DropdownMenuItem>
                        {!isLocal && (
                          <>
                            <DropdownMenuSeparator />
                            <DropdownMenuItem
                              disabled={!canDownload || undownloadedUnreadUrls.length === 0}
                              onSelect={() => rpc("downloadChapters", { chapterUrls: undownloadedUnreadUrls.slice(0, 5) })}
                            >
                              {t("detail.downloadNext", { count: 5 })}
                            </DropdownMenuItem>
                            <DropdownMenuItem
                              disabled={!canDownload || undownloadedUnreadUrls.length === 0}
                              onSelect={() => rpc("downloadChapters", { chapterUrls: undownloadedUnreadUrls })}
                            >
                              {t("detail.downloadAllUnread", { count: undownloadedUnreadUrls.length })}
                            </DropdownMenuItem>
                          </>
                        )}
                        <DropdownMenuSeparator />
                        <DropdownMenuItem
                          disabled={unreadReadableUrls.length === 0}
                          onSelect={() => rpc("markChaptersRead", { chapterUrls: unreadReadableUrls, read: true })}
                        >
                          {t("detail.markAllRead")}
                        </DropdownMenuItem>
                        <DropdownMenuItem
                          disabled={book.readCount === 0}
                          onSelect={() => rpc("markChaptersRead", { chapterUrls: allReadableUrls, read: false })}
                        >
                          {t("detail.markAllUnread")}
                        </DropdownMenuItem>
                        {!isLocal && allDownloadedUrls.length > 0 && (
                          <>
                            <DropdownMenuSeparator />
                            <DropdownMenuItem variant="destructive" onSelect={() => setConfirmDeleteUrls(allDownloadedUrls)}>
                              {t("detail.deleteAllDownloads")}
                            </DropdownMenuItem>
                          </>
                        )}
                      </DropdownMenuContent>
                    </DropdownMenu>
                    <PopoverContent align="end" className="w-[220px] p-2">
                      <form
                        onSubmit={(e) => {
                          e.preventDefault();
                          jumpToNumber();
                        }}
                        className="flex items-center gap-1.5"
                      >
                        <input
                          type="number"
                          min={1}
                          step="any"
                          autoFocus
                          aria-label={t("detail.chapterNumber")}
                          value={jumpInput}
                          onChange={(e) => setJumpInput(e.target.value)}
                          placeholder={t("detail.chapterNumberPlaceholder", { max: book.totalChapters })}
                          className="h-7 min-w-0 flex-1 rounded-control border border-border-strong bg-surface px-2 text-meta text-foreground"
                        />
                        <Button type="submit" variant="primary" size="sm">
                          {t("detail.go")}
                        </Button>
                      </form>
                    </PopoverContent>
                  </Popover>
                </div>
              </div>
            )}

            {listEmpty && (
              <ChapterListEmptyState
                empty={listEmpty}
                onRetry={() => askForChapters(true)}
                secondary={
                  failureAction
                    ? {
                        label: t(failureAction.kind === "signIn" ? "webMenu.logIn" : "detail.openInBrowserWindow"),
                        run: openFailureBrowser,
                      }
                    : undefined
                }
                offline={state.offline}
                onDownload={lockerAction === "download" ? () => bookFileRequest("bookLockerDownload") : undefined}
                // A file kept here opens through the same request: the sidecar reads it instead of downloading.
                onOpenKept={() => bookFileRequest("bookLockerDownload")}
                onImport={async () => {
                  const path = await openFileDialog({ multiple: false, directory: false, filters: [{ name: t("library.books"), extensions: ["epub", "txt"] }] });
                  if (typeof path !== "string") return;
                  // The import preview is on the Library screen.
                  await rpc("showLibrary");
                  await rpc("prepareBookImport", { path });
                }}
              />
            )}

            <div ref={listRef} className="relative" style={{ height: virtualizer.getTotalSize() }}>
              {virtualizer.getVirtualItems().map((item) => {
                const ch = displayedChapters[item.index];
                const readable = !ch.locked && (!state.offline || Boolean(ch.downloaded));
                const isResume = ch.url === book.resumeChapterUrl;
                const isSelected = selectMode && selectedUrls.has(ch.url);
                const readingIdx = readingIndex.get(ch.url) ?? -1;
                const dateStr = ch.uploadDate > 0 ? chapterDate.format(ch.uploadDate) : null;

                const toggleSelectRow = (shiftKey: boolean) => {
                  if (ch.locked) return;
                  if (shiftKey && lastSelectedIdx != null && lastSelectedIdx < displayedChapters.length) {
                    const start = Math.max(0, Math.min(lastSelectedIdx, item.index));
                    const end = Math.min(displayedChapters.length - 1, Math.max(lastSelectedIdx, item.index));
                    setSelectedUrls((prev) => {
                      const next = new Set(prev);
                      for (let i = start; i <= end; i++) {
                        const row = displayedChapters[i];
                        if (row && !row.locked) next.add(row.url);
                      }
                      return next;
                    });
                  } else {
                    setSelectedUrls((prev) => {
                      const next = new Set(prev);
                      if (next.has(ch.url)) next.delete(ch.url);
                      else next.add(ch.url);
                      return next;
                    });
                  }
                  setLastSelectedIdx(item.index);
                };

                // Shown on hover, or while a control in the row has keyboard focus.
                const reveal = "opacity-0 group-hover:opacity-100 group-focus-within:opacity-100 focus-visible:opacity-100";

                return (
                  <div
                    key={item.key}
                    data-index={item.index}
                    ref={virtualizer.measureElement}
                    style={{
                      position: "absolute",
                      top: 0,
                      insetInlineStart: 0,
                      insetInlineEnd: 0,
                      transform: `translateY(${item.start - virtualizer.options.scrollMargin}px)`,
                    }}
                    onContextMenu={(e) => {
                      if (ch.locked) return;
                      e.preventDefault();
                      setChapterMenu({
                        x: e.clientX,
                        y: e.clientY,
                        chapter: ch,
                        indexInReadingOrder: readingIdx,
                      });
                    }}
                    className={cn(
                      "group -mx-3 flex items-center gap-2.5 rounded-control px-3 py-1.5 transition-colors",
                      isSelected
                        ? "bg-accent-soft"
                        : readable || selectMode
                          ? "hover:bg-highlight focus-within:bg-highlight"
                          : "opacity-45",
                    )}
                  >
                    {selectMode && (
                      <button
                        type="button"
                        disabled={ch.locked}
                        aria-label={isSelected ? t("detail.deselectNamed", { name: ch.name }) : t("detail.selectNamed", { name: ch.name })}
                        onClick={(e) => toggleSelectRow(e.shiftKey)}
                        className="flex h-6 w-6 shrink-0 items-center justify-center rounded-control text-accent disabled:opacity-25"
                      >
                        {isSelected ? (
                          <CheckSquare className="h-4 w-4" />
                        ) : (
                          <Square className="h-4 w-4 text-faint" />
                        )}
                      </button>
                    )}

                    <button
                      type="button"
                      disabled={selectMode ? ch.locked : !readable}
                      onClick={(e) => {
                        if (selectMode) {
                          toggleSelectRow(e.shiftKey);
                        } else {
                          rpc("read", { chapterUrl: ch.url });
                        }
                      }}
                      className="min-w-0 flex-1 rounded-control text-start outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed"
                    >
                      <div
                        className={cn(
                          "truncate text-body",
                          ch.locked
                            ? "text-gold"
                            : isResume
                              ? "text-accent"
                              : ch.read
                                ? "text-faint"
                                : "text-foreground",
                        )}
                      >
                        {ch.name}
                      </div>
                      {dateStr && (
                        <div className="text-caption text-faint">{dateStr}</div>
                      )}
                    </button>

                    {/* Quick per-chapter actions */}
                    {ch.locked ? (
                      <Lock className="me-1 h-3.5 w-3.5 shrink-0 text-gold" />
                    ) : (
                      <div className="flex shrink-0 items-center gap-0.5">
                        <IconButton
                          size="sm"
                          label={ch.read ? t("detail.markUnread") : t("detail.markRead")}
                          onClick={() => rpc("markChaptersRead", { chapterUrls: [ch.url], read: !ch.read })}
                          className={reveal}
                        >
                          {ch.read ? <EyeOff /> : <Eye />}
                        </IconButton>

                        {(() => {
                          if (ch.downloaded) {
                            return (
                              <IconButton
                                size="sm"
                                label={isLocal ? t("detail.savedOffline") : t("detail.savedOfflineDelete")}
                                disabled={isLocal}
                                onClick={() => setConfirmDeleteUrls([ch.url])}
                                className="disabled:opacity-100"
                              >
                                <Check />
                              </IconButton>
                            );
                          }
                          if (ch.queueStatus === "DOWNLOADING") {
                            return (
                              <span
                                role="img"
                                aria-label={t("detail.downloading")}
                                className="flex size-7 items-center justify-center text-accent"
                              >
                                <Loader2 className="h-3.5 w-3.5 animate-spin" />
                              </span>
                            );
                          }
                          if (ch.queueStatus === "QUEUED") {
                            return (
                              <span
                                role="img"
                                aria-label={t("detail.queued")}
                                className="flex size-7 items-center justify-center text-faint"
                              >
                                <Clock className="h-3.5 w-3.5" />
                              </span>
                            );
                          }
                          return (
                            <IconButton
                              size="sm"
                              label={ch.queueStatus === "FAILED" ? t("detail.downloadFailedRetry") : t("detail.downloadChapter")}
                              disabled={!canDownload}
                              onClick={() => rpc("downloadChapters", { chapterUrls: [ch.url] })}
                              className={ch.queueStatus === "FAILED" ? "text-destructive" : reveal}
                            >
                              <Download />
                            </IconButton>
                          );
                        })()}
                      </div>
                    )}
                  </div>
                );
              })}
            </div>
          </section>
        </div>
      </div>

      <PointerMenu at={chapterMenu} onClose={() => setChapterMenu(null)}>
        {chapterMenu && (
          <>
            <DropdownMenuItem
              onSelect={() =>
                rpc("markChaptersRead", { chapterUrls: [chapterMenu.chapter.url], read: !chapterMenu.chapter.read })
              }
            >
              {chapterMenu.chapter.read ? t("detail.markUnread") : t("detail.markRead")}
            </DropdownMenuItem>
            {chapterMenu.indexInReadingOrder > 0 && (
              <DropdownMenuItem
                onSelect={() =>
                  rpc("markChaptersRead", {
                    chapterUrls: orderedChapters
                      .slice(0, chapterMenu.indexInReadingOrder + 1)
                      .filter((c) => !c.locked)
                      .map((c) => c.url),
                    read: true,
                  })
                }
              >
                {t("detail.markPreviousRead")}
              </DropdownMenuItem>
            )}
            {!isLocal &&
              (chapterMenu.chapter.downloaded ? (
                <DropdownMenuItem
                  variant="destructive"
                  onSelect={() => setConfirmDeleteUrls([chapterMenu.chapter.url])}
                >
                  {t("detail.deleteDownload")}
                </DropdownMenuItem>
              ) : (
                <DropdownMenuItem
                  disabled={!canDownload}
                  onSelect={() => rpc("downloadChapters", { chapterUrls: [chapterMenu.chapter.url] })}
                >
                  {t("detail.downloadChapter")}
                </DropdownMenuItem>
              ))}
          </>
        )}
      </PointerMenu>

      {/* Resetting asks in its own dialog; this one returns if it is cancelled, so they never stack. */}
      {showEditModal && !confirmResetOverrides && (
        <ModalDialog
          title={t("detail.editMetadata")}
          onClose={cancelEdit}
          widthClass="w-[500px] max-w-[calc(100vw-32px)]"
          footer={
            <>
              <Button variant="ghost" className="-ms-3" onClick={() => setConfirmResetOverrides(true)}>
                {t("detail.resetOverrides")}
              </Button>
              <div className="flex gap-2">
                <Button onClick={cancelEdit} disabled={readingCoverFile}>
                  {t("common.cancel")}
                </Button>
                <Button variant="primary" onClick={saveOverrides} disabled={readingCoverFile}>
                  {t("common.save")}
                </Button>
              </div>
            </>
          }
        >
          <div className="flex flex-col gap-3.5 text-meta">
            <label className="flex flex-col gap-1">
              <span className="text-muted-foreground">{t("detail.fieldTitle")}</span>
              <input
                value={editTitle}
                onChange={(e) => setEditTitle(e.target.value)}
                placeholder={book.sourceNovel.title}
                className={textField}
              />
            </label>
            <label className="flex flex-col gap-1">
              <span className="text-muted-foreground">{t("detail.fieldAuthor")}</span>
              <input
                value={editAuthor}
                onChange={(e) => setEditAuthor(e.target.value)}
                placeholder={book.sourceNovel.author ?? t("detail.unknown")}
                className={textField}
              />
            </label>
            <div className="flex flex-col gap-1">
              <span className="text-muted-foreground">{t("detail.fieldStatus")}</span>
              <OptionSelect
                label={t("detail.fieldStatus")}
                value={editStatus}
                onChange={setEditStatus}
                className="w-full max-w-none"
                options={[
                  {
                    value: "",
                    label: t("detail.sourceDefault", { status: novelStatusLabel(book.sourceNovel.status) ?? t("status.unknown") }),
                  },
                  ...STATUS_OPTIONS.map((o) => ({ value: o.value, label: t(o.label) })),
                ]}
              />
            </div>
            <label className="flex flex-col gap-1">
              <span className="text-muted-foreground">{t("detail.fieldGenres")}</span>
              <input
                value={editGenres}
                onChange={(e) => setEditGenres(e.target.value)}
                placeholder={book.sourceNovel.genres.join(", ") || t("detail.genresPlaceholder")}
                className={textField}
              />
            </label>
            <div className="flex flex-col gap-1">
              <label htmlFor="custom-cover-url" className="text-muted-foreground">{t("detail.customCover")}</label>
              <div className="flex gap-2">
                {editCover.startsWith("data:") ? (
                  <div className="flex h-8 min-w-0 flex-1 items-center gap-2 rounded-control bg-surface px-2">
                    <img src={editCover} alt="" className="h-7 w-5 shrink-0 rounded-sm object-cover" />
                    <span className="truncate text-muted-foreground">{t("detail.imageFromFile")}</span>
                  </div>
                ) : (
                  <input
                    id="custom-cover-url"
                    value={editCover}
                    onChange={(e) => setEditCover(e.target.value)}
                    // An imported book's own cover is image data, not an address.
                    placeholder={/^https?:/i.test(book.sourceNovel.thumbnailUrl ?? "") ? book.sourceNovel.thumbnailUrl! : "https://…"}
                    className={cn(textField, "min-w-0 flex-1")}
                  />
                )}
                <Button
                  disabled={state.busy || readingCoverFile}
                  onClick={() => void chooseCoverFile()}
                >
                  {readingCoverFile ? t("detail.reading") : t("detail.chooseFile")}
                </Button>
                {editCover && (
                  <Button variant="ghost" onClick={() => setEditCover("")}>
                    {t("common.clear")}
                  </Button>
                )}
              </div>
            </div>
            <label className="flex flex-col gap-1">
              <span className="text-muted-foreground">{t("detail.synopsis")}</span>
              <textarea
                rows={4}
                value={editDesc}
                onChange={(e) => setEditDesc(e.target.value)}
                placeholder={book.sourceNovel.description ?? t("detail.synopsisPlaceholder")}
                className="rounded-control border border-border-strong bg-surface p-3 text-body"
              />
            </label>
          </div>
        </ModalDialog>
      )}

      {confirmDeleteUrls && (
        <ConfirmDialog
          title={
            confirmDeleteUrls.length === 1
              ? t("detail.deleteDownloadTitle")
              : t("detail.deleteDownloadsTitle", { count: confirmDeleteUrls.length })
          }
          message={t("detail.deleteDownloadsMessage")}
          confirmLabel={t("common.delete")}
          onCancel={() => setConfirmDeleteUrls(null)}
          onConfirm={() => {
            const urls = confirmDeleteUrls;
            setConfirmDeleteUrls(null);
            void rpc("deleteDownloads", { chapterUrls: urls }).catch(() => {});
          }}
        />
      )}

      {confirmCloudDelete && (
        <ConfirmDialog
          title={t("bookLocker.deleteTitle")}
          message={t("bookLocker.deleteText")}
          confirmLabel={t("bookLocker.delete")}
          onCancel={() => setConfirmCloudDelete(false)}
          onConfirm={() => {
            setConfirmCloudDelete(false);
            bookFileRequest("bookLockerDelete");
          }}
        />
      )}

      {confirmResetOverrides && (
        <ConfirmDialog
          title={t("detail.resetTitle")}
          message={t("detail.resetMessage")}
          confirmLabel={t("detail.reset")}
          onCancel={() => setConfirmResetOverrides(false)}
          onConfirm={() => {
            setConfirmResetOverrides(false);
            resetOverrides();
          }}
        />
      )}

      {showShareCard && (
        <ShareNovelModal
          book={book}
          sourceName={isLocal || sourceInfo ? sourceName : null}
          coverBaseUrl={coverBaseUrl}
          offline={state.offline}
          onClose={() => setShowShareCard(false)}
        />
      )}

      {showMigrateModal && (
        <MigrateModal
          book={book}
          migration={
            state.migration &&
            state.migration.sourceId === book.sourceId &&
            state.migration.novelUrl === book.novelUrl
              ? state.migration
              : null
          }
          coverBaseUrl={coverBaseUrl}
          offline={state.offline}
          busy={state.busy}
          error={state.error}
          onClose={() => setShowMigrateModal(false)}
        />
      )}

      {showCoverLightbox && cover && (
        <ImageLightbox
          src={cover}
          alt={book.novel.title}
          onClose={() => setShowCoverLightbox(false)}
        />
      )}

      {showScrollTop && (
        <IconButton
          size="lg"
          side="left"
          label={t("detail.scrollToTop")}
          onClick={() => scrollRef.current?.scrollTo({ top: 0, behavior: "smooth" })}
          className="fixed end-6 bottom-5 z-20 bg-popover text-foreground shadow-popover hover:bg-popover animate-modal-enter"
        >
          <ArrowUp className="size-4" />
        </IconButton>
      )}
    </div>
  );
}

/** Estimated chapter row height; rows are measured after mount, so this only seeds the layout. */
const CHAPTER_ROW_HEIGHT = 46;

/** The Chapters section of a novel with no chapters: why, and what the user can do about it. */
function ChapterListEmptyState({
  empty,
  onRetry,
  onImport,
  onDownload,
  onOpenKept,
  offline,
  secondary,
}: {
  empty: ChapterListEmpty;
  onRetry: () => void;
  /** Beside Try again on a failed list: sign in, or open the novel's page, in the source browser. */
  secondary?: { label: string; run: () => void };
  onImport: () => void;
  /** Download from cloud, when the empty state is a file in the Book Locker that can be fetched now. */
  onDownload?: () => void;
  /** Open book, for a book whose file is on this computer and has no chapters yet. */
  onOpenKept: () => void;
  offline: boolean;
}) {
  const { t } = useI18n();
  let busy = false;
  let title: string;
  let body: string | null;
  let action: { label: string; run: () => void } | null = null;
  switch (empty.kind) {
    case "loading":
    case "idle": {
      const source = empty.kind === "loading" ? empty.source : null;
      title = t("chapterList.loading");
      body = source ? t("chapterList.loadingFrom", { source }) : null;
      busy = true;
      break;
    }
    case "sourceMissing":
      title = empty.source ? t("chapterList.sourceMissing", { source: empty.source }) : t("chapterList.sourceMissingUnnamed");
      body = t("chapterList.sourceMissingBody");
      action = { label: t("chapterList.openExtensions"), run: () => void rpc("showExtensions").catch(() => {}) };
      break;
    case "offline":
      title = t("chapterList.offline");
      body = t("chapterList.offlineBody");
      break;
    case "unsupported":
      title = t("chapterList.unsupported");
      body = t("chapterList.unsupportedBody");
      break;
    case "failed":
      title = t("chapterList.failed");
      body = empty.message;
      action = { label: t("chapterList.retry"), run: onRetry };
      break;
    case "notFetched":
      title = t("chapterList.notFetched");
      body = t("chapterList.notFetchedBody");
      action = { label: t("chapterList.load"), run: onRetry };
      break;
    case "empty":
      title = t("chapterList.empty");
      body = t("chapterList.emptyBody");
      action = { label: t("chapterList.retry"), run: onRetry };
      break;
    case "localFile":
      title = t("chapterList.localFile");
      body = t("chapterList.localFileBody");
      action = { label: t("chapterList.importBook"), run: onImport };
      break;
    case "keptFile":
      title = t("bookLocker.keptFileTitle");
      if (empty.status.kind === "downloading") {
        body = t("common.loading");
        busy = true;
        break;
      }
      body = empty.status.kind === "failed" ? t(bookFileStatusKey(empty.status)!) : t("bookLocker.keptFile");
      action = { label: t("bookLocker.openFile"), run: onOpenKept };
      break;
    case "cloudFile": {
      const { status } = empty;
      title = t("bookLocker.cloudOnlyTitle");
      if (status.kind === "downloading") {
        body = t("bookLocker.downloading");
        busy = true;
        break;
      }
      body = status.kind === "failed" ? t(bookFileStatusKey(status)!) : t("bookLocker.cloudOnly");
      if (offline) body += " " + t("chapterList.offlineBody");
      else if (onDownload) action = { label: status.kind === "failed" ? t("bookLocker.retry") : t("bookLocker.download"), run: onDownload };
      break;
    }
  }
  return (
    <div role="status" aria-live="polite" className="flex flex-col items-center px-6 py-10 text-center">
      {busy && <Loader2 className="mb-3 size-5 animate-spin text-faint" />}
      <h3 className="text-title font-semibold text-foreground">{title}</h3>
      {body && <p className="mt-1 max-w-[420px] text-body text-muted-foreground">{body}</p>}
      {action && (
        <div className="mt-4 flex flex-wrap items-center justify-center gap-2">
          <Button variant="primary" onClick={action.run}>{action.label}</Button>
          {empty.kind === "failed" && secondary && <Button variant="secondary" onClick={secondary.run}>{secondary.label}</Button>}
        </div>
      )}
    </div>
  );
}

/** One imported book's Book Locker line: where its file is, why a transfer failed, and what helps. */
function BookFileLine({
  status,
  action,
  offline,
  onAction,
}: {
  status: BookFileStatus;
  action: "download" | "uploadAgain" | "delete" | null;
  offline: boolean;
  onAction: () => void;
}) {
  const { t } = useI18n();
  const key = bookFileStatusKey(status);
  if (!key) return null;
  const busy = status.kind === "uploading" || status.kind === "downloading" || status.kind === "deleting";
  const failed = status.kind === "failed";
  return (
    <div
      role="status"
      aria-live="polite"
      className={cn("mt-1.5 flex flex-wrap items-center gap-x-2 gap-y-1 text-meta", failed ? "text-destructive" : "text-muted-foreground")}
    >
      <span className="inline-flex items-center gap-1.5">
        {busy && <Loader2 className="size-3.5 animate-spin" />}
        {t(key)}
      </span>
      {action && (
        <Button size="sm" disabled={offline} onClick={onAction}>
          {action === "download" ? t("bookLocker.download") : failed ? t("bookLocker.retry") : t("bookLocker.upload")}
        </Button>
      )}
    </div>
  );
}
