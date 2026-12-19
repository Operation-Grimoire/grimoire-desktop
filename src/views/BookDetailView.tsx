import { useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { useVirtualizer } from "@tanstack/react-virtual";
import { open as openFileDialog, save } from "@tauri-apps/plugin-dialog";
import {
  ArrowLeft,
  ArrowLeftRight,
  ArrowUp,
  BookOpen,
  Bookmark,
  BookmarkPlus,
  Check,
  CheckCheck,
  CheckSquare,
  ChevronDown,
  Clock,
  Cloud,
  CloudDownload,
  CloudOff,
  CloudUpload,
  Copy,
  Crosshair,
  Download,
  ExternalLink,
  Globe,
  Eye,
  EyeOff,
  FileDown,
  FileUp,
  Hash,
  Loader2,
  Lock,
  MoreHorizontal,
  Pencil,
  Play,
  Puzzle,
  RefreshCw,
  Share2,
  Square,
  Star,
  Trash2,
  LogIn,
  TriangleAlert,
  WifiOff,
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
import { useToast } from "../components/Toast";
import { onSourceBrowserClosed, openSourceBrowser, sourceLoginOptions } from "../api/sourceBrowser";
import { nextChapterSort, splitChapterSort, type ChapterSortField, type SortDirection } from "../utils/chapterSort";
import { sourcePage, sourceSites } from "../utils/sourcePage";
import { chapterFailureAction, chapterListEmpty, shouldListChapters, shouldRetryAfterBrowser, type ChapterListEmpty } from "../utils/chapterListing";
import { bookFileAction, bookFileStatus, bookFileStatusKey, bookLockerFile, type BookFileStatus } from "../utils/bookLocker";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { IconButton } from "@/components/ui/icon-button";
import { Separator } from "@/components/ui/separator";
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
    const close = () => setChapterMenu(null);
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== "Escape") return;
      // Let active modals, menus and popovers handle Escape first.
      if (showEditModal || showMigrateModal || showShareCard || confirmDeleteUrls || confirmResetOverrides || showCoverLightbox) return;
      if (chapterMenu) {
        e.preventDefault();
        e.stopPropagation();
        setChapterMenu(null);
        return;
      }
      if (document.querySelector(OVERLAY_SELECTOR)) return;
      if (selectMode) {
        e.preventDefault();
        e.stopPropagation();
        setSelectMode(false);
        setSelectedUrls(new Set());
        setLastSelectedIdx(null);
      }
    };
    window.addEventListener("click", close);
    window.addEventListener("keydown", onKey, true);
    return () => {
      window.removeEventListener("click", close);
      window.removeEventListener("keydown", onKey, true);
    };
  }, [
    chapterMenu,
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

  const metaDot = <span aria-hidden className="text-faint">·</span>;

  return (
    <div className="relative flex h-full flex-col">
      <HeaderBar
        title={
          <>
            <IconButton label={t("common.back")} onClick={() => rpc("back")} className="rounded-full">
              <ArrowLeft className="size-4 rtl:-scale-x-100" />
            </IconButton>
            <span data-tauri-drag-region className="truncate text-[14px] font-medium text-foreground">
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
                <Pencil />
                {t("detail.editMetadataCover")}
              </DropdownMenuItem>
              {book.downloadedCount > 0 && (
                <DropdownMenuItem disabled={state.busy} onSelect={() => void exportEpub()}>
                  <FileDown />
                  {t("detail.exportEpub")}
                </DropdownMenuItem>
              )}
              {canMigrate && (
                <DropdownMenuItem disabled={state.offline} onSelect={() => setShowMigrateModal(true)}>
                  <ArrowLeftRight />
                  {state.offline ? t("detail.goOnlineToMigrate") : t("detail.migrateToAnother")}
                </DropdownMenuItem>
              )}
              <DropdownMenuItem onSelect={() => setShowShareCard(true)}>
                <Share2 />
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
                    <CloudOff />
                    {t("bookLocker.delete")}
                  </DropdownMenuItem>
                </>
              )}
              {webPage && (
                <>
                  <DropdownMenuSeparator />
                  {webWindow && (
                    <DropdownMenuItem disabled={state.offline} onSelect={openWebWindow}>
                      <Globe />
                      {t("detail.openInBrowserWindow")}
                    </DropdownMenuItem>
                  )}
                  <DropdownMenuItem onSelect={() => void openExternalUrl(webPage.url).catch(() => {})}>
                    <ExternalLink />
                    {t("common.openInBrowser")}
                  </DropdownMenuItem>
                  <DropdownMenuItem onSelect={() => copyNovelUrl(webPage.url)}>
                    <Copy />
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
        }}
        className="relative flex-1 overflow-y-auto animate-view-enter"
      >
        <div className="mx-auto max-w-[920px] px-7 pt-6 pb-10">
          {state.exportNotice && <p role="status" className="mb-4 text-body text-muted-foreground">{state.exportNotice}</p>}
          {/* Hero: cover, title, metadata, actions */}
          <div className="flex flex-col gap-6 sm:flex-row">
            <button
              type="button"
              disabled={!cover}
              onClick={() => cover && setShowCoverLightbox(true)}
              aria-label={cover ? t("detail.viewFullCover") : undefined}
              className="group relative h-[201px] w-[134px] shrink-0 overflow-hidden rounded-surface border border-border-strong bg-surface shadow-md transition-transform duration-150 enabled:cursor-zoom-in enabled:hover:scale-[1.015] disabled:cursor-default"
            >
              <CoverImage src={cover} alt={book.novel.title} iconClassName="h-8 w-8 opacity-40" loading="eager" />
            </button>

            <div className="flex min-w-0 flex-1 flex-col">
              <h1 className="select-text text-[22px] leading-7 font-semibold tracking-[-0.015em] text-foreground">
                {book.novel.title}
              </h1>

              <div className="mt-1.5 flex flex-wrap items-center gap-x-1.5 gap-y-1 text-meta text-muted-foreground">
                {book.novel.author && (
                  <>
                    <span className="select-text">{book.novel.author}</span>
                    {metaDot}
                  </>
                )}
                <span>{novelStatusLabel(book.novel.status) ?? t("status.unknown")}</span>
                {metaDot}
                {isLocal || sourceInfo ? (
                  <span>{sourceName}</span>
                ) : (
                  <Badge variant="warn">
                    <Puzzle />
                    {sourceName}
                  </Badge>
                )}
              </div>
              <div className="mt-0.5 flex flex-wrap items-center gap-x-1.5 text-meta text-muted-foreground tabular-nums">
                <span>{t("detail.readOf", { read: book.readCount, total: book.totalChapters - book.lockedCount })}</span>
                {book.lockedCount > 0 && (
                  <>
                    {metaDot}
                    <span className="inline-flex items-center gap-1 text-gold">
                      <Lock className="size-3" />
                      {t("detail.lockedCount", { count: book.lockedCount })}
                    </span>
                  </>
                )}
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
                <div className="mt-3 flex flex-wrap gap-1">
                  {(showAllGenres ? genres : genres.slice(0, GENRE_LIMIT)).map((genre) => (
                    <span key={genre} className="rounded-control bg-highlight px-1.5 py-px text-caption text-muted-foreground">
                      {genre}
                    </span>
                  ))}
                  {genres.length > GENRE_LIMIT && (
                    <button
                      type="button"
                      onClick={() => setShowAllGenres((v) => !v)}
                      className="rounded-control px-1.5 py-px text-caption font-medium text-accent hover:bg-accent-soft"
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
                    className="rounded-full px-5"
                  >
                    <Play className="fill-current" />
                    {readLabel}
                  </Button>
                )}

                {book.favorite ? (
                  <DropdownMenu>
                    <DropdownMenuTrigger asChild>
                      <Button size="lg" className="rounded-full border-accent/40 bg-accent-soft text-accent hover:bg-accent-soft hover:border-accent/60">
                        <Bookmark className="fill-current" />
                        {t("detail.inLibrary")}
                        <ChevronDown className="size-3 opacity-70" />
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
                        <Trash2 />
                        {t("library.removeFromLibrary")}
                      </DropdownMenuItem>
                    </DropdownMenuContent>
                  </DropdownMenu>
                ) : (
                  <Button size="lg" className="rounded-full" onClick={() => rpc("favorite")}>
                    <BookmarkPlus />
                    {t("detail.addToLibrary")}
                  </Button>
                )}

                {book.favorite && !isLocal && <NewChapterAlertsButton book={book} />}

                <Popover>
                  <PopoverTrigger asChild>
                    <Button
                      size="lg"
                      className={cn(
                        "rounded-full",
                        book.userRating != null && "border-gold/40 bg-gold-soft text-gold hover:bg-gold-soft hover:border-gold/60",
                      )}
                    >
                      <Star className={book.userRating != null ? "fill-current" : undefined} />
                      {book.userRating != null ? t("detail.ratingOutOf", { rating: book.userRating }) : t("detail.rate")}
                    </Button>
                  </PopoverTrigger>
                  <PopoverContent align="start" className="w-[236px]">
                    <div className="flex items-center justify-between text-caption font-semibold text-faint">
                      <span>{t("detail.yourRating")}</span>
                      {book.userRating != null && (
                        <PopoverClose
                          onClick={() =>
                            rpc("setBookRating", { sourceId: book.sourceId, novelUrl: book.novelUrl, rating: null })
                          }
                          className="text-destructive hover:underline"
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
                            "h-8 rounded-control border text-meta font-semibold tabular-nums transition-colors",
                            book.userRating === score
                              ? "border-gold bg-gold-soft text-gold"
                              : "border-border bg-surface hover:border-border-strong",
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
                  "select-text whitespace-pre-line text-body text-muted-foreground",
                  !expandedDesc && "line-clamp-3",
                )}
              >
                {renderRichText(description)}
              </div>
              {(descClamped || expandedDesc) && (
                <button
                  type="button"
                  aria-expanded={expandedDesc}
                  onClick={() => setExpandedDesc((v) => !v)}
                  className="mt-1 text-meta font-medium text-accent hover:underline"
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
                className="flex min-h-11 flex-wrap items-center gap-1 rounded-surface border border-accent/40 bg-accent-soft/60 px-1.5 py-1.5"
              >
                <IconButton size="sm" label={t("detail.exitSelection")} onClick={finishSelection}>
                  <X />
                </IconButton>
                <span className="px-1 text-meta font-semibold tabular-nums text-accent">
                  {t("common.selectedCount", { count: selectedReadable.length })}
                </span>
                <Separator orientation="vertical" className="mx-1 data-[orientation=vertical]:h-4" />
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
                      <Download className="text-accent" />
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
                    <CheckCheck className="text-accent" />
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
                    <EyeOff />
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
                      <Trash2 />
                      {t("detail.deleteCount", { count: selectedDownloaded.length })}
                    </Button>
                  )}
                </div>
              </div>
            ) : (
              <div className="flex min-h-11 flex-wrap items-center gap-2 border-b border-border pb-2">
                <div className="me-auto flex items-baseline gap-2">
                  <h2 id="chapters-title" className="text-title font-semibold text-foreground">
                    {t("detail.chapters")}
                  </h2>
                  <span className="text-meta tabular-nums text-faint">
                    {displayedChapters.length !== book.totalChapters
                      ? `${displayedChapters.length} / ${book.totalChapters}`
                      : book.totalChapters}
                  </span>
                </div>

                <ToggleGroup
                  type="single"
                  aria-label={t("detail.chapterFilter")}
                  value={chapterFilter}
                  onValueChange={(value) => value && setChapterFilter(value as ChapterFilter)}
                >
                  {filters.map(([id, label, count]) => (
                    <ToggleGroupItem key={id} value={id}>
                      {label}
                      <span className="text-[10.5px] tabular-nums opacity-80">{count}</span>
                    </ToggleGroupItem>
                  ))}
                </ToggleGroup>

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
                        <Button variant="ghost" size="icon" aria-label={t("detail.bulkActions")} className="rounded-lg">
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
                          <Crosshair />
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
                          <Hash />
                          {t("detail.jumpToNumber")}
                        </DropdownMenuItem>
                      )}
                      <DropdownMenuItem disabled={orderedChapters.length === 0} onSelect={() => setSelectMode(true)}>
                        <CheckSquare />
                        {t("detail.selectMultiple")}
                      </DropdownMenuItem>
                      {!isLocal && (
                        <>
                          <DropdownMenuSeparator />
                          <DropdownMenuItem
                            disabled={!canDownload || undownloadedUnreadUrls.length === 0}
                            onSelect={() => rpc("downloadChapters", { chapterUrls: undownloadedUnreadUrls.slice(0, 5) })}
                          >
                            <Download className="text-accent" />
                            {t("detail.downloadNext", { count: 5 })}
                          </DropdownMenuItem>
                          <DropdownMenuItem
                            disabled={!canDownload || undownloadedUnreadUrls.length === 0}
                            onSelect={() => rpc("downloadChapters", { chapterUrls: undownloadedUnreadUrls })}
                          >
                            <Download className="text-accent" />
                            {t("detail.downloadAllUnread", { count: undownloadedUnreadUrls.length })}
                          </DropdownMenuItem>
                        </>
                      )}
                      <DropdownMenuSeparator />
                      <DropdownMenuItem
                        disabled={unreadReadableUrls.length === 0}
                        onSelect={() => rpc("markChaptersRead", { chapterUrls: unreadReadableUrls, read: true })}
                      >
                        <CheckCheck />
                        {t("detail.markAllRead")}
                      </DropdownMenuItem>
                      <DropdownMenuItem
                        disabled={book.readCount === 0}
                        onSelect={() => rpc("markChaptersRead", { chapterUrls: allReadableUrls, read: false })}
                      >
                        <EyeOff />
                        {t("detail.markAllUnread")}
                      </DropdownMenuItem>
                      {!isLocal && allDownloadedUrls.length > 0 && (
                        <>
                          <DropdownMenuSeparator />
                          <DropdownMenuItem variant="destructive" onSelect={() => setConfirmDeleteUrls(allDownloadedUrls)}>
                            <Trash2 />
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
                        className="h-7 min-w-0 flex-1 rounded-control border border-border bg-surface px-2 text-meta text-foreground focus:border-accent focus:outline-none"
                      />
                      <Button type="submit" variant="primary" size="sm">
                        {t("detail.go")}
                      </Button>
                    </form>
                  </PopoverContent>
                </Popover>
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
                        signIn: failureAction.kind === "signIn",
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
                      width: "100%",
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
                      "group flex items-center gap-2.5 border-b border-border px-2 py-2 transition-colors",
                      isSelected
                        ? "bg-accent-soft/70"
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
                              ? "font-medium text-accent"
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
                          className={cn("rounded-full", ch.read ? "text-faint" : cn(reveal, "hover:text-accent"))}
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
                                className="rounded-full text-accent hover:bg-destructive-soft hover:text-destructive disabled:opacity-100"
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
                              className={cn(
                                "rounded-full",
                                ch.queueStatus === "FAILED" ? "text-destructive" : reveal,
                              )}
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

      {/* Chapter context menu */}
      {chapterMenu && (
        <div
          role="menu"
          style={{
            left: Math.min(chapterMenu.x, window.innerWidth - 220),
            top: Math.min(chapterMenu.y, window.innerHeight - 170),
          }}
          onClick={(e) => e.stopPropagation()}
          className="fixed z-50 w-[210px] rounded-surface border border-border-strong bg-popover p-1 text-meta shadow-popover"
        >
          <button
            type="button"
            role="menuitem"
            onClick={() => {
              const ch = chapterMenu.chapter;
              setChapterMenu(null);
              rpc("markChaptersRead", { chapterUrls: [ch.url], read: !ch.read });
            }}
            className="flex h-8 w-full items-center gap-2 rounded-control px-2 text-start hover:bg-highlight"
          >
            {chapterMenu.chapter.read ? <EyeOff className="h-3.5 w-3.5" /> : <Eye className="h-3.5 w-3.5" />}
            {chapterMenu.chapter.read ? t("detail.markUnread") : t("detail.markRead")}
          </button>

          {chapterMenu.indexInReadingOrder > 0 && (
            <button
              type="button"
              role="menuitem"
              onClick={() => {
                const prevUrls = orderedChapters
                  .slice(0, chapterMenu.indexInReadingOrder + 1)
                  .filter((c) => !c.locked)
                  .map((c) => c.url);
                setChapterMenu(null);
                rpc("markChaptersRead", { chapterUrls: prevUrls, read: true });
              }}
              className="flex h-8 w-full items-center gap-2 rounded-control px-2 text-start hover:bg-highlight"
            >
              <CheckCheck className="h-3.5 w-3.5" />
              {t("detail.markPreviousRead")}
            </button>
          )}

          {!isLocal && (chapterMenu.chapter.downloaded ? (
            <button
              type="button"
              role="menuitem"
              onClick={() => {
                const url = chapterMenu.chapter.url;
                setChapterMenu(null);
                setConfirmDeleteUrls([url]);
              }}
              className="flex h-8 w-full items-center gap-2 rounded-control px-2 text-start text-destructive hover:bg-destructive-soft"
            >
              <Trash2 className="h-3.5 w-3.5" />
              {t("detail.deleteDownload")}
            </button>
          ) : (
            <button
              type="button"
              role="menuitem"
              disabled={!canDownload}
              onClick={() => {
                const url = chapterMenu.chapter.url;
                setChapterMenu(null);
                rpc("downloadChapters", { chapterUrls: [url] });
              }}
              className="flex h-8 w-full items-center gap-2 rounded-control px-2 text-start hover:bg-highlight disabled:opacity-40"
            >
              <Download className="h-3.5 w-3.5 text-accent" />
              {t("detail.downloadChapter")}
            </button>
          ))}
        </div>
      )}

      {/* Edit Metadata & Cover Override modal */}
      {showEditModal && (
        <ModalDialog
          title={t("detail.editMetadata")}
          onClose={cancelEdit}
          widthClass="w-[500px] max-w-[calc(100vw-32px)]"
          footer={
            <>
              <button
                type="button"
                onClick={() => setConfirmResetOverrides(true)}
                className="text-meta font-medium text-destructive hover:underline"
              >
                {t("detail.resetOverrides")}
              </button>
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
            <p className="text-[12px] text-muted-foreground">
              {t("detail.editHint")}
            </p>
            <label className="flex flex-col gap-1">
              <span className="text-muted-foreground">{t("detail.fieldTitle")}</span>
              <input
                value={editTitle}
                onChange={(e) => setEditTitle(e.target.value)}
                placeholder={book.sourceNovel.title}
                className="h-9 rounded-control border border-border bg-background px-3 focus:border-accent focus:outline-none"
              />
            </label>
            <label className="flex flex-col gap-1">
              <span className="text-muted-foreground">{t("detail.fieldAuthor")}</span>
              <input
                value={editAuthor}
                onChange={(e) => setEditAuthor(e.target.value)}
                placeholder={book.sourceNovel.author ?? t("detail.unknown")}
                className="h-9 rounded-control border border-border bg-background px-3 focus:border-accent focus:outline-none"
              />
            </label>
            <div className="flex flex-col gap-1">
              <span className="text-muted-foreground">{t("detail.fieldStatus")}</span>
              <OptionSelect
                label={t("detail.fieldStatus")}
                value={editStatus}
                onChange={setEditStatus}
                className="h-9 w-full max-w-none"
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
                className="h-9 rounded-control border border-border bg-background px-3 focus:border-accent focus:outline-none"
              />
            </label>
            <div className="flex flex-col gap-1">
              <label htmlFor="custom-cover-url" className="text-muted-foreground">{t("detail.customCover")}</label>
              <div className="flex gap-2">
                {editCover.startsWith("data:") ? (
                  <div className="flex h-9 min-w-0 flex-1 items-center gap-2 rounded-control border border-border bg-background px-2">
                    <img src={editCover} alt="" className="h-7 w-5 shrink-0 rounded-sm object-cover" />
                    <span className="truncate text-muted-foreground">{t("detail.imageFromFile")}</span>
                  </div>
                ) : (
                  <input
                    id="custom-cover-url"
                    value={editCover}
                    onChange={(e) => setEditCover(e.target.value)}
                    placeholder={book.sourceNovel.thumbnailUrl ?? "https://…"}
                    className="h-9 min-w-0 flex-1 rounded-control border border-border bg-background px-3 focus:border-accent focus:outline-none"
                  />
                )}
                <Button
                  size="lg"
                  disabled={state.busy || readingCoverFile}
                  onClick={() => void chooseCoverFile()}
                  className="text-meta"
                >
                  {readingCoverFile ? t("detail.reading") : t("detail.chooseFile")}
                </Button>
                {editCover && (
                  <Button size="lg" variant="ghost" onClick={() => setEditCover("")} className="text-meta">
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
                className="rounded-control border border-border bg-background p-3 focus:border-accent focus:outline-none"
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
          className="fixed end-7 bottom-6 z-20 rounded-full border border-border-strong bg-popover text-foreground shadow-popover hover:border-accent hover:bg-popover hover:text-accent animate-modal-enter"
        >
          <ArrowUp className="size-4" />
        </IconButton>
      )}
    </div>
  );
}

/** Estimated chapter row height; rows are measured after mount, so this only seeds the layout. */
const CHAPTER_ROW_HEIGHT = 53;

// One formatter for every row; constructing Intl formatters per row is slow.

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
  secondary?: { label: string; signIn: boolean; run: () => void };
  onImport: () => void;
  /** Download from cloud, when the empty state is a file in the Book Locker that can be fetched now. */
  onDownload?: () => void;
  /** Open book, for a book whose file is on this computer and has no chapters yet. */
  onOpenKept: () => void;
  offline: boolean;
}) {
  const { t } = useI18n();
  let icon = <Loader2 className="h-5 w-5 animate-spin" />;
  let title: string;
  let body: string;
  let action: { label: string; run: () => void } | null = null;
  switch (empty.kind) {
    case "loading":
    case "idle": {
      const source = empty.kind === "loading" ? empty.source : null;
      title = t("chapterList.loading");
      body = source ? t("chapterList.loadingFrom", { source }) : t("chapterList.loadingBody");
      break;
    }
    case "sourceMissing":
      icon = <Puzzle className="h-5 w-5" />;
      title = empty.source ? t("chapterList.sourceMissing", { source: empty.source }) : t("chapterList.sourceMissingUnnamed");
      body = t("chapterList.sourceMissingBody");
      action = { label: t("chapterList.openExtensions"), run: () => void rpc("showExtensions").catch(() => {}) };
      break;
    case "offline":
      icon = <WifiOff className="h-5 w-5" />;
      title = t("chapterList.offline");
      body = t("chapterList.offlineBody");
      break;
    case "unsupported":
      icon = <Puzzle className="h-5 w-5" />;
      title = t("chapterList.unsupported");
      body = t("chapterList.unsupportedBody");
      break;
    case "failed":
      icon = <TriangleAlert className="h-5 w-5" />;
      title = t("chapterList.failed");
      body = empty.message;
      action = { label: t("chapterList.retry"), run: onRetry };
      break;
    case "notFetched":
      icon = <RefreshCw className="h-5 w-5" />;
      title = t("chapterList.notFetched");
      body = t("chapterList.notFetchedBody");
      action = { label: t("chapterList.load"), run: onRetry };
      break;
    case "empty":
      icon = <BookOpen className="h-5 w-5" />;
      title = t("chapterList.empty");
      body = t("chapterList.emptyBody");
      action = { label: t("chapterList.retry"), run: onRetry };
      break;
    case "localFile":
      icon = <FileUp className="h-5 w-5" />;
      title = t("chapterList.localFile");
      body = t("chapterList.localFileBody");
      action = { label: t("chapterList.importBook"), run: onImport };
      break;
    case "keptFile":
      title = t("bookLocker.keptFileTitle");
      if (empty.status.kind === "downloading") {
        body = t("common.loading");
        break;
      }
      icon = empty.status.kind === "failed" ? <TriangleAlert className="h-5 w-5" /> : <BookOpen className="h-5 w-5" />;
      body = empty.status.kind === "failed" ? t(bookFileStatusKey(empty.status)!) : t("bookLocker.keptFile");
      action = { label: t("bookLocker.openFile"), run: onOpenKept };
      break;
    case "cloudFile": {
      const { status } = empty;
      title = t("bookLocker.cloudOnlyTitle");
      if (status.kind === "downloading") {
        body = t("bookLocker.downloading");
        break;
      }
      icon = status.kind === "failed" ? <TriangleAlert className="h-5 w-5" /> : <CloudDownload className="h-5 w-5" />;
      body = status.kind === "failed" ? t(bookFileStatusKey(status)!) : t("bookLocker.cloudOnly");
      if (offline) body += " " + t("chapterList.offlineBody");
      else if (onDownload) action = { label: status.kind === "failed" ? t("bookLocker.retry") : t("bookLocker.download"), run: onDownload };
      break;
    }
  }
  return (
    <div
      role="status"
      aria-live="polite"
      className="mt-4 flex flex-col items-center rounded-2xl border border-dashed border-[var(--border-hairline)] px-6 py-10 text-center"
    >
      <div className="flex h-11 w-11 items-center justify-center rounded-2xl border border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-muted)]">
        {icon}
      </div>
      <h3 className="mt-3.5 text-[14px] font-semibold text-[var(--text-primary)]">{title}</h3>
      <p className="mt-1.5 max-w-[380px] text-[13px] leading-relaxed text-[var(--text-secondary)]">{body}</p>
      {action && empty.kind === "failed" ? (
        <div className="mt-4 flex flex-wrap items-center justify-center gap-2">
          <Button variant="primary" onClick={action.run}>
            <RefreshCw />
            {action.label}
          </Button>
          {secondary && (
            <Button variant="secondary" onClick={secondary.run}>
              {secondary.signIn ? <LogIn /> : <Globe />}
              {secondary.label}
            </Button>
          )}
        </div>
      ) : action && (
        <button
          type="button"
          onClick={action.run}
          className="mt-4 rounded-full bg-[var(--accent)] px-4 py-2 text-[13px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90 active:scale-[0.98]"
        >
          {action.label}
        </button>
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
  const icon = busy ? (
    <Loader2 className="size-3.5 animate-spin" />
  ) : failed ? (
    <TriangleAlert className="size-3.5" />
  ) : status.kind === "saved" || status.kind === "cloudOnly" ? (
    <Cloud className="size-3.5" />
  ) : status.kind === "waiting" ? (
    <CloudUpload className="size-3.5" />
  ) : (
    <CloudOff className="size-3.5" />
  );
  return (
    <div
      role="status"
      aria-live="polite"
      className={cn("mt-1.5 flex flex-wrap items-center gap-x-2 gap-y-1 text-meta", failed ? "text-destructive" : "text-muted-foreground")}
    >
      <span className="inline-flex items-center gap-1.5">
        {icon}
        <span>{t(key)}</span>
      </span>
      {action && (
        <button
          type="button"
          disabled={offline}
          onClick={onAction}
          className="rounded-control px-1.5 py-px font-medium text-accent hover:bg-accent-soft disabled:opacity-50"
        >
          {action === "download" ? t("bookLocker.download") : failed ? t("bookLocker.retry") : t("bookLocker.upload")}
        </button>
      )}
    </div>
  );
}
