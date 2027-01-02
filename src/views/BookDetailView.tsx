import { useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { useVirtualizer } from "@tanstack/react-virtual";
import { open as openFileDialog, save } from "@tauri-apps/plugin-dialog";
import { ArrowLeft, ArrowUp, ChevronDown, Globe, Loader2, Monitor, Cloud, MoreHorizontal, RefreshCw, SearchX, Star, TriangleAlert, X } from "lucide-react";
import type { Chapter, ReaderState } from "../api/types";
import { coverUrl, openExternalUrl, rpc } from "../api/client";
import { novelStatusLabel, uniqueGenres } from "../utils/novelMeta";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { useI18n, type MessageKey } from "../i18n";
import { renderRichText } from "../utils/safeHtml";
import { HeaderBar } from "../components/HeaderBar";
import { SearchPill } from "../components/SearchPill";
import { ChapterRow } from "../components/ChapterRow";
import { SortTrigger } from "../components/SortTrigger";
import { NewChapterAlertsButton } from "../components/NewChapterAlertsButton";
import { ConfirmDialog } from "../components/ConfirmDialog";
import { EmptyState } from "../components/EmptyState";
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
import { useLibraryRemoval } from "../components/useLibraryRemoval";
import { onSourceBrowserClosed, openSourceBrowser, sourceLoginOptions } from "../api/sourceBrowser";
import { nextChapterSort, splitChapterSort, type ChapterSortField, type SortDirection } from "../utils/chapterSort";
import { sourcePage, sourceSites } from "../utils/sourcePage";
import { CHAPTER_ROW_HEIGHT, chapterNumbers, chapterPercent, matchesChapter } from "../utils/chapterRows";
import { asksToSignIn, chapterFailureAction, chapterListEmpty, installableExtensionForSource, keptListIssue, shouldListChapters, shouldRetryAfterBrowser, updateIssueMessage, type ChapterListEmpty } from "../utils/chapterListing";
import { formatChapterNumber, formatCount, formatPercent, formatProgress } from "../utils/format";
import { removalBook } from "../utils/libraryRemoval";
import { readButtonLabel } from "../utils/readButton";
import { cloudReadLabel, deleteMessageKey, downloadFailureKey, bookFileAction, bookFileStatus, bookFileStatusKey, bookLockerFile, type BookFileStatus, type LastCopy, type LocalDeletion } from "../utils/bookLocker";
import { bookFilePause, cloudPause, cloudPauseText, type CloudPause } from "../utils/cloudAccount";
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
  onOpenExtensions,
}: {
  state: ReaderState;
  coverBaseUrl: string | null;
  onOpenExtensions?: (query?: string) => void;
}) {
  const book = state.book;
  const [deleteCopy, setDeleteCopy] = useState<{id: number; chapterSession?: string} | null>(null);
  const { t, lang } = useI18n();
  const { showToast } = useToast();
  const removal = useLibraryRemoval(state.cloud);
  const [desktopPrefs] = useDesktopPrefs();
  const chapterDate = useMemo(
    () => new Intl.DateTimeFormat(lang, { month: "short", day: "numeric", year: "numeric" }),
    [lang],
  );
  const percentFormat = useMemo(() => new Intl.NumberFormat(lang, { style: "percent" }), [lang]);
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
  const [confirmCloudDelete, setConfirmCloudDelete] = useState<string | null>(null);
  // The deleted copy's warning: what the Book Locker holds of this file, looked at just before, and the file it was for.
  const [deleteLocal, setDeleteLocal] = useState<LocalDeletion | null>(null);
  const [checkingCopy, setCheckingCopy] = useState(false);
  const [chapterMenu, setChapterMenu] = useState<{
    x: number;
    y: number;
    chapter: Chapter;
    indexInReadingOrder: number;
  } | null>(null);
  const [deletion, setDeletion] = useState<{ urls: string[]; wholeBook: boolean } | null>(null);
  const confirmDeleteUrls = deletion?.urls;
  const setConfirmDeleteUrls = (urls: string[] | null, wholeBook = false) =>
    setDeletion(urls ? { urls, wholeBook } : null);
  const [confirmResetOverrides, setConfirmResetOverrides] = useState(false);
  // Set while the chapter menu hands focus to the jump-to-number field instead of back to its trigger.
  const jumpFromMenu = useRef(false);
  // Set while the chapter menu closes on "Jump to current chapter": its own focus return would scroll back up to it.
  const currentFromMenu = useRef(false);
  const bulkMenuRef = useRef<HTMLButtonElement>(null);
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
    setConfirmCloudDelete(null);
    setDeleteLocal(null);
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

  const numbers = useMemo(() => {
    const values = chapterNumbers(orderedChapters);
    const chars = values.reduce<number>((max, n) => (n == null ? max : Math.max(max, formatChapterNumber(n, lang).length)), 2);
    return { values, chars };
  }, [orderedChapters, lang]);
  const dated = useMemo(() => orderedChapters.some((c) => c.uploadDate > 0), [orderedChapters]);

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
    const q = chapterQuery.trim();
    return q ? list.filter((c) => matchesChapter(c.name, numbers.values[readingIndex.get(c.url)!], q)) : list;
  }, [orderedChapters, book?.chapterSortOrder, chapterFilter, chapterQuery, numbers, readingIndex]);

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
  const keptIssue = keptListIssue(state.updateIssues, book);
  // A source keeps its original identity, even when its extension isn't installed here.
  const locker = state.cloud?.email ? state.cloud.bookLocker : undefined;
  const lockerFile = book && locker ? bookLockerFile(locker, book.novelUrl, book.sourceId) : null;
  // The reason a download failed arrives with the state, around the answer: the toast reads it a moment later.
  const lockerFileRef = useRef(lockerFile);
  lockerFileRef.current = lockerFile;
  const lockerStatus = locker && lockerFile ? bookFileStatus(locker, lockerFile) : null;
  const sourceInfo = state.sources.find((s) => s.sourceId === book?.sourceId);
  const numbered = book?.chapters?.length && book.chapters.every((ch, index) => ch.url === `${book.novelUrl}/${index}`);
  const whole = Boolean(book && book.sourceId !== "0" &&
    (book.sourceOriginal || lockerFile?.local || lockerFile?.inCloud || (sourceInfo ? sourceInfo.epub : numbered)));
  const remote = lockerFile?.inCloud && !lockerFile.local && !book?.downloadedCount;
  const needsEpub = whole && !remote && !book?.downloadedCount;
  const legacy = Boolean(whole && book?.downloadedCount && !book.sourceOriginal);
  const lockerAction = lockerStatus && lockerFile && locker
    ? bookFileAction(lockerStatus, lockerFile, whole, locker.limitBytes) : null;
  const bookFileRequest = (
    method: "bookLockerDownload" | "bookLockerDelete" | "bookLockerUploadAgain" | "deleteSourceDownload",
    deletion?: LocalDeletion | null,
    open = false,
  ) => {
    if (!book) return;
    rpc<boolean | null>(method, {
      sourceId: book.sourceId,
      novelUrl: book.novelUrl,
      expectedSha256: confirmCloudDelete,
      open,
      // Only the file the person was told about is deleted.
      localSha256: deletion?.sha256 ?? "",
      localSize: deletion?.size ?? 0,
    }).then((done) => {
      if (done === false && method === "bookLockerDownload") {
        window.setTimeout(() => showToast(t(downloadFailureKey(lockerFileRef.current)), "error"), 50);
      } else if (done === false && method === "deleteSourceDownload") {
        showToast(t("errors.generic"), "error");
      }
    }).catch((err) => showToast(String(err), "error"));
  };
  // One fresh look at the Book Locker before the last copy of a book goes: nothing is lost when it holds the same file.
  const askDeleteLocal = () => {
    if (!book) return;
    if (book.sourceId === "0") {
      bookFileRequest("deleteSourceDownload");
      return;
    }
    if (!locker || !lockerFile) {
      setDeleteLocal({ kind: "local", book: bookIdentity });
      return;
    }
    const identity = bookIdentity;
    setCheckingCopy(true);
    rpc<LastCopy>("sourceLastCopy", { sourceId: book.sourceId, novelUrl: book.novelUrl })
      .catch((): LastCopy => ({ kind: "unknown" }))
      .then((copy) => {
        setCheckingCopy(false);
        const deletion: LocalDeletion = { kind: copy.kind, sha256: copy.sha256 ?? undefined, size: copy.size ?? undefined, book: identity };
        if (copy.kind === "same") bookFileRequest("deleteSourceDownload", deletion);
        else setDeleteLocal(deletion);
      });
  };
  // A download that fails or is cancelled changes nothing: the file and the chapters stay as they were.
  const redownload = () => rpc("refreshBook").catch((err) => showToast(String(err), "error"));
  const knownSource = book ? (book.sourceName ?? state.knownSourceNames?.[book.sourceId] ?? null) : null;
  const listInput = book && !whole ? {
    sourceId: book.sourceId,
    totalChapters: book.totalChapters,
    installedSource: state.sources.find((s) => s.sourceId === book.sourceId)?.name ?? null,
    knownSource,
    offline: state.offline,
    listing: book.chapterListing,
    askFailed: listAskFailed === bookIdentity,
    bookFile: lockerStatus && lockerFile ? { status: lockerStatus, inCloud: lockerFile.inCloud, local: lockerFile.local } : null,
  } : null;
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
  const status = novelStatusLabel(book.novel.status);
  const isLocal = book.sourceId === "0";
  const singleFile = isLocal || whole;
  const place = lockerFile?.chapter;
  const showSummary = whole && (remote || needsEpub);
  const syncedSourceName = book.chapterListing?.sourceName ?? knownSource;
  const sourceName = isLocal
    ? (book.novelUrl.startsWith("txt:") ? "TXT" : "EPUB")
    : sourceInfo?.name ?? (syncedSourceName ? t("detail.sourceNotInstalled", { source: syncedSourceName }) : t("detail.sourceUninstalled"));
  const cover = coverUrl(coverBaseUrl, book.novel.thumbnailUrl);
  // The engine names a first chapter to open for a novel that was never opened too.
  const startChapter = orderedChapters.find((c) => c.url === book.continueChapterUrl && !c.locked);
  const canReadTarget =
    startChapter != null && (!state.offline || Boolean(startChapter.downloaded));
  const readLabel = readButtonLabel(startChapter, { started: book.started, imported: isLocal, lang }, t);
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
  const canMigrate = !isLocal && state.sources.length > 0;
  const refreshing = state.busy || Boolean(book.chapterListing?.loading);
  const openExtensions = (query?: string) => {
    if (onOpenExtensions) onOpenExtensions(query);
    else void rpc("showExtensions").catch(() => {});
  };
  const installableRow =
    listEmpty?.kind === "sourceMissing"
      ? installableExtensionForSource(state.extensionRows, book.sourceId)
      : null;
  const installProgress =
    installableRow
      ? (state.extensionInstalls?.find(
          (i) => i.repository === installableRow.repository && i.pkg === installableRow.pkg,
        ) ?? null)
      : null;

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
      currentFromMenu.current = true;
      virtualizer.scrollToIndex(idx, { align: "center" });
    } else {
      showToast(t("detail.clearFilterToLocate"), "info");
    }
  };

  /** Once its row is on screen, the current chapter takes the focus the menu had. */
  const focusCurrentChapter = () => {
    requestAnimationFrame(() =>
      requestAnimationFrame(() => {
        const row = listRef.current?.querySelector<HTMLButtonElement>('button[aria-current="true"]:not(:disabled)');
        (row ?? bulkMenuRef.current)?.focus({ preventScroll: true });
      }),
    );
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

  const selectable = (chapters: Chapter[]) => chapters.filter((c) => !c.locked).map((c) => c.url);
  const alsoSelect = (chapters: Chapter[]) => setSelectedUrls((prev) => new Set([...prev, ...selectable(chapters)]));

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
    // Every chapter of an imported book is on this computer.
    ...(singleFile ? [] : [["DOWNLOADED", t("detail.filterDownloaded"), book.downloadedCount] as const]),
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
              dir="auto"
              className={cn("truncate text-title font-semibold transition-opacity", titleHidden ? "opacity-100" : "opacity-0")}
            >
              {book.novel.title}
            </span>
          </>
        }
        actions={
          !singleFile && (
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
                      ? syncedSourceName
                        ? t("detail.sourceNotInstalled", { source: syncedSourceName })
                        : t("detail.sourceUninstalled")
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
              {/* The source's file again, while the source is here and the file is on this device. */}
              {whole && book.downloadedCount > 0 && book.sourceOriginal && sourceInfo && (
                <DropdownMenuItem disabled={refreshing || state.offline || Boolean(lockerFile?.transfer)} onSelect={() => void redownload()}>
                  {t(refreshing ? "detail.downloading" : "bookLocker.again")}
                </DropdownMenuItem>
              )}
              {(whole || (book.sourceId === "0" && lockerFile?.localMatchesCloud)) && book.downloadedCount > 0 && (
                <DropdownMenuItem variant="destructive" disabled={state.busy || checkingCopy || Boolean(lockerFile?.transfer)}
                  onSelect={askDeleteLocal}>
                  {t("detail.deleteDownload")}
                </DropdownMenuItem>
              )}
              {lockerFile?.inCloud && (whole ? remote : lockerFile.local) && (
                <>
                  <DropdownMenuSeparator />
                  <DropdownMenuItem
                    variant="destructive"
                    disabled={state.offline || Boolean(lockerFile.transfer)}
                    onSelect={() => setConfirmCloudDelete(lockerFile.cloudHash ?? "")}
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

      <div className="relative flex min-h-0 flex-1 flex-col">
        <div
          ref={scrollRef}
          onScroll={(e) => {
            const top = e.currentTarget.scrollTop;
            if (top > 480 !== showScrollTop) setShowScrollTop(top > 480);
            if (top > 48 !== titleHidden) setTitleHidden(top > 48);
          }}
          className={cn("relative", pageScroll)}
        >
          {/* The space below the last row keeps the back-to-top button off it. */}
          <div className={cn(pageColumn, "pb-20")}>
            {state.exportNotice && <p role="status" className="mb-4 text-body text-muted-foreground">{state.exportNotice}</p>}
            {keptIssue && (
              <div role="status" className="mb-4 flex items-center gap-3 rounded-control bg-warn-soft px-3 py-2 text-meta text-warn">
                <TriangleAlert aria-hidden className="size-4 shrink-0" />
                <span className="min-w-0 flex-1 wrap-anywhere">{updateIssueMessage(keptIssue.message, t)}</span>
                <Button
                  size="sm"
                  disabled={keptIssue.retrying || state.offline}
                  onClick={() => rpc("retryUpdateIssue", { sourceId: keptIssue.sourceId, novelUrl: keptIssue.novelUrl })}
                >
                  {keptIssue.retrying ? t("updates.retrying") : t("updates.retry")}
                </Button>
                <IconButton
                  label={t("updates.dismiss")}
                  onClick={() => rpc("dismissUpdateIssue", { sourceId: keptIssue.sourceId, novelUrl: keptIssue.novelUrl })}
                >
                  <X />
                </IconButton>
              </div>
            )}
            {!!book.recovery?.length && (
              <section className="mb-5 space-y-2">
                <h2 className="text-lg font-semibold">{t("review.title")}</h2>
                {book.recovery.map((item) => (
                  <div key={item.id} className="flex flex-wrap items-center gap-3">
                    <div className="min-w-36 flex-1 break-words">
                      <span>{item.title}</span>
                      <p className="text-muted-foreground">
                        {[
                          item.read == null ? null : t(item.read ? "review.read" : "review.unread"),
                          item.place && t("review.place"),
                          t(item.hasCopy ? "review.device" : "review.noCopy"),
                        ].filter(Boolean).join(" · ")}
                      </p>
                    </div>
                    {item.hasCopy && (
                      <Button onClick={() => rpc("openSavedCopy", { id: item.id, chapterSession: state.chapterSession })}>
                        {t("review.open")}
                      </Button>
                    )}
                    <Button onClick={() => setDeleteCopy({ id: item.id, chapterSession: state.chapterSession })}>
                      {t("common.delete")}
                    </Button>
                  </div>
                ))}
                {deleteCopy && <ConfirmDialog title={t("common.delete")} message={t("review.remove")}
                  confirmLabel={t("common.delete")} onCancel={() => setDeleteCopy(null)}
                  onConfirm={() => { void rpc("deleteSavedCopy", deleteCopy); setDeleteCopy(null); }} />}
              </section>
            )}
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
                <h1 dir="auto" className="min-w-0 text-display font-semibold tracking-[-0.015em] wrap-anywhere text-foreground select-text">
                  {book.novel.title}
                </h1>

                {book.novel.author && (
                  <div dir="auto" className="mt-1 text-body wrap-anywhere text-muted-foreground select-text">{book.novel.author}</div>
                )}
                <div className="mt-1 flex flex-wrap items-center gap-x-4 gap-y-1 text-body text-muted-foreground">
                  {status && <span>{status}</span>}
                  {isLocal || sourceInfo ? <span>{sourceName}</span> : <Badge variant="warn">{sourceName}</Badge>}
                </div>

                {legacy && !remote && (
                  <Button size="sm" className="mt-2 self-start" disabled={refreshing || state.offline || !sourceInfo}
                    onClick={() => rpc("refreshBook")}>{t("bookLocker.again")}</Button>
                )}
                {whole && book.sourceOriginal && !locker && <BookFileLine status={{ kind: "keptLocal" }} action={null} offline onAction={() => {}} />}
                {lockerStatus && lockerFile && listEmpty?.kind !== "cloudFile" && listEmpty?.kind !== "keptFile" && (
                  <BookFileLine
                    status={lockerStatus}
                    action={lockerAction}
                    offline={state.offline}
                    pause={state.cloud ? bookFilePause(lockerStatus, cloudPause(state.cloud, state.offline)) : null}
                    onAction={() => {
                      // Deleting again asks first, as Delete from cloud in the menu does.
                      if (lockerAction === "delete") setConfirmCloudDelete(lockerFile.cloudHash ?? "");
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
                  {(remote || needsEpub || startChapter) && (
                    <Button
                      variant="primary"
                      size="lg"
                      className="max-w-full"
                      disabled={remote ? state.offline || Boolean(lockerFile?.transfer && lockerFile.transfer !== "downloading") : needsEpub ? refreshing || state.offline || !sourceInfo : !canReadTarget}
                      onClick={() => {
                        if (remote) bookFileRequest("bookLockerDownload", null, true);
                        else if (needsEpub) void rpc("refreshBook");
                        else if (startChapter) void rpc("read", { chapterSession: state.chapterSession, chapterUrl: startChapter.url, fromContinue: true });
                      }}
                    >
                      <span className="truncate">
                        {remote ? t(cloudReadLabel(lockerFile, book.started), { number: place ?? 0 })
                          : needsEpub ? t(refreshing ? "detail.downloading" : "bookLocker.epub") : readLabel}
                      </span>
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
                        <DropdownMenuItem variant="destructive" onSelect={() => removal.remove([removalBook(book)])}>
                          {t("library.removeFromLibrary")}
                        </DropdownMenuItem>
                      </DropdownMenuContent>
                    </DropdownMenu>
                  ) : (
                    <Button size="lg" onClick={() => rpc("favorite")}>
                      {t("detail.addToLibrary")}
                    </Button>
                  )}

                  {book.favorite && !singleFile && <NewChapterAlertsButton book={book} />}

                  <Popover>
                    <PopoverTrigger asChild>
                      <Button size="lg">
                        <Star className={book.userRating != null ? "fill-current text-gold" : undefined} />
                        {book.userRating != null ? <bdi dir="ltr">{formatProgress(book.userRating, 10)}</bdi> : t("detail.rate")}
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
                            {formatCount(score)}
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
                  dir="auto"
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

            {/* Chapters: one toolbar row over the list. Choosing several opens a bar below the page. */}
            {showSummary ? (
              <div className="mt-6 flex flex-wrap gap-x-5 gap-y-1 text-body text-muted-foreground">
                {Boolean(lockerFile?.read) && <span>{t("migrate.readCount", { count: lockerFile!.read! })}</span>}
                {place && <span>{t("bookLocker.chapter", { number: place })}</span>}
              </div>
            ) : <section aria-labelledby="chapters-title" className="mt-6">
              <div className="flex min-h-11 flex-wrap items-center justify-end gap-2 pb-1">
                <h2 id="chapters-title" className="me-auto text-title font-semibold text-foreground">
                  {t("detail.chapters")}
                </h2>

                {!listEmpty && (
                  <>
                    <ToggleGroup
                      type="single"
                      aria-label={t("detail.chapterFilter")}
                      value={chapterFilter}
                      onValueChange={(value) => value && setChapterFilter(value as ChapterFilter)}
                    >
                      {filters.map(([id, label, count]) => (
                        <ToggleGroupItem key={id} value={id}>
                          {label}
                          <span className="text-faint tabular-nums">{formatCount(count)}</span>
                        </ToggleGroupItem>
                      ))}
                    </ToggleGroup>

                    <div className="flex items-center gap-2">
                      <SearchPill
                        value={chapterQuery}
                        onChange={setChapterQuery}
                        placeholder={t("detail.filterChapters")}
                        className="w-[196px]"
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
                              <Button ref={bulkMenuRef} variant="ghost" size="icon" aria-label={t("detail.bulkActions")}>
                                <MoreHorizontal className="size-4" />
                              </Button>
                            </DropdownMenuTrigger>
                          </PopoverAnchor>
                          <DropdownMenuContent
                            align="end"
                            className="w-72"
                            onCloseAutoFocus={(e) => {
                              // The jump field takes focus instead of the menu button.
                              if (jumpFromMenu.current) {
                                e.preventDefault();
                                jumpFromMenu.current = false;
                              } else if (currentFromMenu.current) {
                                e.preventDefault();
                                currentFromMenu.current = false;
                                focusCurrentChapter();
                              }
                            }}
                          >
                            {book.started && book.resumeChapterUrl && (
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
                            <DropdownMenuItem disabled={selectMode} onSelect={() => setSelectMode(true)}>
                              {t("detail.selectMultiple")}
                            </DropdownMenuItem>
                            {!singleFile && (
                              <>
                                <DropdownMenuSeparator />
                                <DropdownMenuItem
                                  disabled={!canDownload || undownloadedUnreadUrls.length === 0}
                                  onSelect={() => rpc("downloadChapters", { chapterSession: state.chapterSession, chapterUrls: undownloadedUnreadUrls.slice(0, 5) })}
                                >
                                  {t("detail.downloadNext", { count: 5 })}
                                </DropdownMenuItem>
                                <DropdownMenuItem
                                  disabled={!canDownload || undownloadedUnreadUrls.length === 0}
                                  onSelect={() => rpc("downloadChapters", { chapterSession: state.chapterSession, chapterUrls: undownloadedUnreadUrls })}
                                >
                                  {t("detail.downloadAllUnread", { count: undownloadedUnreadUrls.length })}
                                </DropdownMenuItem>
                              </>
                            )}
                            <DropdownMenuSeparator />
                            <DropdownMenuItem
                              disabled={unreadReadableUrls.length === 0}
                              onSelect={() => rpc("markChaptersRead", { chapterSession: state.chapterSession, chapterUrls: unreadReadableUrls, askedUrls: allReadableUrls, read: true })}
                            >
                              {t("detail.markAllRead")}
                            </DropdownMenuItem>
                            <DropdownMenuItem
                              disabled={!book.started}
                              onSelect={() => rpc("markChaptersRead", { chapterSession: state.chapterSession, chapterUrls: orderedChapters.map((c) => c.url), read: false })}
                            >
                              {t("detail.markAllUnread")}
                            </DropdownMenuItem>
                            {!singleFile && allDownloadedUrls.length > 0 && (
                              <>
                                <DropdownMenuSeparator />
                                <DropdownMenuItem variant="destructive" onSelect={() => setConfirmDeleteUrls(allDownloadedUrls, true)}>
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
                              className="h-7 min-w-0 flex-1 [appearance:textfield] rounded-control border border-border-strong bg-surface px-2 text-meta text-foreground [&::-webkit-inner-spin-button]:appearance-none [&::-webkit-outer-spin-button]:appearance-none"
                            />
                            <Button type="submit" variant="primary" size="sm">
                              {t("detail.go")}
                            </Button>
                          </form>
                        </PopoverContent>
                      </Popover>
                    </div>
                  </>
                )}
              </div>

              {!listEmpty && displayedChapters.length === 0 && (
                <EmptyState
                  icon={SearchX}
                  title={t("detail.noMatchingChapters")}
                  actionLabel={chapterQuery.trim() ? t("common.clearSearch") : t("common.clearFilters")}
                  onAction={() => (chapterQuery.trim() ? setChapterQuery("") : setChapterFilter("ALL"))}
                />
              )}

              {listEmpty && (
                <ChapterListEmptyState
                  empty={listEmpty}
                  onRetry={() => askForChapters(true)}
                  installSource={
                    installableRow
                      ? {
                          name: syncedSourceName ?? installableRow.name,
                          downloading: installProgress != null && installProgress.error == null,
                          percent:
                            installProgress && installProgress.totalBytes > 0
                              ? Math.min(100, Math.floor((installProgress.bytesRead * 100) / installProgress.totalBytes))
                              : null,
                          error: installProgress?.error ?? null,
                          disabled: state.offline || state.busy,
                          run: () =>
                            void rpc("installExtension", {
                              repository: installableRow.repository,
                              pkg: installableRow.pkg,
                            }).catch(() => {}),
                        }
                      : undefined
                  }
                  onOpenExtensions={openExtensions}
                  browser={
                    failureAction
                      ? {
                          label: t(failureAction.kind === "signIn" ? "webMenu.logIn" : "detail.openInBrowserWindow"),
                          run: openFailureBrowser,
                          first: failureAction.kind === "signIn" && asksToSignIn(listEmpty),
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

              <div ref={listRef} className="relative mt-1" style={{ height: virtualizer.getTotalSize() }}>
                {virtualizer.getVirtualItems().map((item) => {
                  const ch = displayedChapters[item.index];
                  const readingIdx = readingIndex.get(ch.url) ?? -1;
                  const number = numbers.values[readingIdx] ?? null;
                  const percent = chapterPercent(ch);

                  const toggleSelectRow = (shiftKey: boolean) => {
                    if (ch.locked) return;
                    if (shiftKey && lastSelectedIdx != null && lastSelectedIdx < displayedChapters.length) {
                      const start = Math.max(0, Math.min(lastSelectedIdx, item.index));
                      const end = Math.min(displayedChapters.length - 1, Math.max(lastSelectedIdx, item.index));
                      alsoSelect(displayedChapters.slice(start, end + 1));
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

                  return (
                    <ChapterRow
                      key={item.key}
                      chapter={ch}
                      number={number}
                      numberLabel={number == null ? null : formatChapterNumber(number, lang)}
                      numberChars={numbers.chars}
                      percent={percent == null ? null : percentFormat.format(percent / 100)}
                      date={ch.uploadDate > 0 ? chapterDate.format(ch.uploadDate) : null}
                      dated={dated}
                      current={book.started && ch.url === book.resumeChapterUrl}
                      readable={!ch.locked && (!state.offline || Boolean(ch.downloaded))}
                      local={Boolean(singleFile)}
                      canDownload={canDownload}
                      selecting={selectMode}
                      selected={selectMode && selectedUrls.has(ch.url)}
                      style={{
                        position: "absolute",
                        top: 0,
                        insetInlineStart: 0,
                        insetInlineEnd: 0,
                        height: item.size,
                        transform: `translateY(${item.start - virtualizer.options.scrollMargin}px)`,
                      }}
                      onOpen={() => void rpc("read", { chapterSession: state.chapterSession, chapterUrl: ch.url }).catch(() => {})}
                      onSelect={toggleSelectRow}
                      onToggleRead={() => rpc("markChaptersRead", { chapterSession: state.chapterSession, chapterUrls: [ch.url], read: !ch.read })}
                      onDownload={() => rpc("downloadChapters", { chapterSession: state.chapterSession, chapterUrls: [ch.url] })}
                      onDeleteDownload={() => setConfirmDeleteUrls([ch.url])}
                      onContextMenu={(e) => {
                        if (ch.locked) return;
                        e.preventDefault();
                        setChapterMenu({ x: e.clientX, y: e.clientY, chapter: ch, indexInReadingOrder: readingIdx });
                      }}
                    />
                  );
                })}
              </div>
            </section>}
          </div>
        </div>
        {showScrollTop && (
          <IconButton
            size="lg"
            side="left"
            label={t("detail.scrollToTop")}
            onClick={() => scrollRef.current?.scrollTo({ top: 0, behavior: "smooth" })}
            className="absolute end-6 bottom-5 z-20 bg-popover text-foreground shadow-popover hover:bg-popover animate-modal-enter"
          >
            <ArrowUp className="size-4" />
          </IconButton>
        )}
      </div>

      {selectMode && (
        <div role="region" aria-label={t("detail.selectionRegion")} className="shrink-0 border-t border-border bg-popover px-6 py-2">
          <div className="mx-auto flex max-w-[912px] flex-wrap items-center gap-1">
            <IconButton side="top" label={t("detail.exitSelection")} onClick={finishSelection}>
              <X />
            </IconButton>
            <span className="px-1 text-meta font-semibold tabular-nums text-foreground" aria-live="polite">
              {t("common.selectedCount", { count: selectedReadable.length })}
            </span>
            <Button variant="ghost" onClick={() => setSelectedUrls(new Set(selectable(displayedChapters)))}>
              {t("common.selectAll")}
            </Button>
            {lastSelectedIdx != null && lastSelectedIdx < displayedChapters.length && (
              <>
                <Button variant="ghost" onClick={() => alsoSelect(displayedChapters.slice(0, lastSelectedIdx + 1))}>
                  {t("detail.selectAbove")}
                </Button>
                <Button variant="ghost" onClick={() => alsoSelect(displayedChapters.slice(lastSelectedIdx))}>
                  {t("detail.selectBelow")}
                </Button>
              </>
            )}
            <div className="ms-auto flex flex-wrap items-center gap-1">
              {!singleFile && (
                <Button
                  variant="ghost"
                  disabled={!canDownload || selectedDownloadable.length === 0}
                  onClick={() => {
                    const urls = selectedDownloadable;
                    void rpc("downloadChapters", { chapterSession: state.chapterSession, chapterUrls: urls })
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
                variant="ghost"
                disabled={state.busy || selectedReadable.length === 0}
                onClick={() => {
                  void rpc("markChaptersRead", { chapterSession: state.chapterSession, chapterUrls: selectedReadable, read: true });
                  finishSelection();
                }}
              >
                {t("detail.markRead")}
              </Button>
              <Button
                variant="ghost"
                disabled={state.busy || selectedReadable.length === 0}
                onClick={() => {
                  void rpc("markChaptersRead", { chapterSession: state.chapterSession, chapterUrls: selectedReadable, read: false });
                  finishSelection();
                }}
              >
                {t("detail.markUnread")}
              </Button>
              {!singleFile && selectedDownloaded.length > 0 && (
                <Button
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
        </div>
      )}

      <PointerMenu at={chapterMenu} onClose={() => setChapterMenu(null)}>
        {chapterMenu && (
          <>
            <DropdownMenuItem
              onSelect={() =>
                rpc("markChaptersRead", { chapterSession: state.chapterSession, chapterUrls: [chapterMenu.chapter.url], read: !chapterMenu.chapter.read })
              }
            >
              {chapterMenu.chapter.read ? t("detail.markUnread") : t("detail.markRead")}
            </DropdownMenuItem>
            {chapterMenu.indexInReadingOrder > 0 && (
              <DropdownMenuItem
                onSelect={() =>
                  rpc("markChaptersRead", { chapterSession: state.chapterSession,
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
            {!singleFile &&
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
                  onSelect={() => rpc("downloadChapters", { chapterSession: state.chapterSession, chapterUrls: [chapterMenu.chapter.url] })}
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

      {removal.dialog}

      {confirmDeleteUrls && (
        <ConfirmDialog
          title={
            deletion?.wholeBook ? t("detail.deleteAllDownloads") : confirmDeleteUrls.length === 1
              ? t("detail.deleteDownloadTitle")
              : t("detail.deleteDownloadsTitle", { count: confirmDeleteUrls.length })
          }
          message={t("detail.deleteDownloadsMessage")}
          confirmLabel={t("common.delete")}
          onCancel={() => setConfirmDeleteUrls(null)}
          onConfirm={() => {
            const urls = confirmDeleteUrls;
            setConfirmDeleteUrls(null);
            void rpc("deleteDownloads", { chapterSession: state.chapterSession, chapterUrls: urls }).catch(() => {});
          }}
        />
      )}

      {deleteLocal && deleteLocal.book === bookIdentity && (
        <ConfirmDialog title={t("bookLocker.deleteDownload")} message={t(deleteMessageKey(deleteLocal.kind))}
          confirmLabel={t("detail.deleteDownload")} onCancel={() => setDeleteLocal(null)}
          onConfirm={() => { const deletion = deleteLocal; setDeleteLocal(null); bookFileRequest("deleteSourceDownload", deletion); }} />
      )}
      {confirmCloudDelete !== null && (
        <ConfirmDialog
          title={t("bookLocker.deleteTitle")}
          message={t("bookLocker.deleteText")}
          confirmLabel={t("bookLocker.delete")}
          onCancel={() => setConfirmCloudDelete(null)}
          onConfirm={() => {
            setConfirmCloudDelete(null);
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
          state={state}
          book={book}
          sourceName={sourceName}
          coverBaseUrl={coverBaseUrl}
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
    </div>
  );
}

/** The Chapters section of a novel with no chapters: why, and what the user can do about it. */
function ChapterListEmptyState({
  empty,
  onRetry,
  installSource,
  onOpenExtensions,
  onImport,
  onDownload,
  onOpenKept,
  offline,
  browser,
}: {
  empty: ChapterListEmpty;
  onRetry: () => void;
  /** Direct inline install when the missing source matches an installable catalog extension. */
  installSource?: {
    name: string;
    downloading: boolean;
    percent: number | null;
    error: string | null;
    disabled: boolean;
    run: () => void;
  };
  onOpenExtensions?: (query?: string) => void;
  /**
   * Beside Try again on a failed list: sign in, or open the novel's page, in the source browser. It comes [first]
   * when trying again cannot work before it.
   */
  browser?: { label: string; run: () => void; first: boolean };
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
  let alertMessage: string | null = null;
  let actions: { label: string; run: () => void; disabled?: boolean; loading?: boolean }[] = [];
  const openExt = (query?: string) => {
    if (onOpenExtensions) onOpenExtensions(query);
    else void rpc("showExtensions").catch(() => {});
  };
  switch (empty.kind) {
    case "loading":
    case "idle": {
      const source = empty.kind === "loading" ? empty.source : null;
      title = t("chapterList.loading");
      body = source ? t("chapterList.loadingFrom", { source }) : null;
      busy = true;
      break;
    }
    case "sourceMissing": {
      const sourceLabel = empty.source ?? installSource?.name ?? null;
      title = sourceLabel ? t("chapterList.sourceMissing", { source: sourceLabel }) : t("chapterList.sourceMissingUnnamed");
      body = t(installSource ? "chapterList.sourceInstallBody" : "chapterList.sourceMissingBody");
      if (installSource) {
        if (installSource.error) alertMessage = installSource.error;
        const installLabel = installSource.downloading
          ? installSource.percent != null
            ? `${t("chapterList.installingSource", { source: installSource.name })} ${formatPercent(installSource.percent)}`
            : t("chapterList.installingSource", { source: installSource.name })
          : t("chapterList.installSource", { source: installSource.name });
        actions = [
          {
            label: installLabel,
            run: installSource.run,
            disabled: installSource.disabled || installSource.downloading,
            loading: installSource.downloading,
          },
          { label: t("chapterList.openExtensions"), run: () => openExt(sourceLabel ?? undefined) },
        ];
      } else {
        actions = [{ label: t("chapterList.openExtensions"), run: () => openExt(sourceLabel ?? undefined) }];
      }
      break;
    }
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
      actions = [
        { label: t("chapterList.retry"), run: onRetry },
        ...(browser ? [{ label: browser.label, run: browser.run }] : []),
      ];
      if (browser?.first) actions.reverse();
      break;
    case "notFetched":
      title = t("chapterList.notFetched");
      body = t("chapterList.notFetchedBody");
      actions = [{ label: t("chapterList.load"), run: onRetry }];
      break;
    case "empty":
      title = t("chapterList.empty");
      body = t("chapterList.emptyBody");
      actions = [{ label: t("chapterList.retry"), run: onRetry }];
      break;
    case "localFile":
      title = t("chapterList.localFile");
      body = t("chapterList.localFileBody");
      actions = [{ label: t("chapterList.importBook"), run: onImport }];
      break;
    case "keptFile":
      title = t("bookLocker.keptFileTitle");
      if (empty.status.kind === "downloading") {
        body = t("common.loading");
        busy = true;
        break;
      }
      body = empty.status.kind === "failed" ? t(bookFileStatusKey(empty.status)!) : t("bookLocker.keptFile");
      actions = [{ label: t("bookLocker.openFile"), run: onOpenKept }];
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
      else if (onDownload) actions = [{ label: status.kind === "failed" ? t("bookLocker.retry") : t("bookLocker.download"), run: onDownload }];
      break;
    }
  }
  return (
    <div role="status" aria-live="polite" className="flex flex-col items-center px-6 py-10 text-center">
      {busy && <Loader2 className="mb-3 size-5 animate-spin text-faint" />}
      <h3 className="text-title font-semibold text-foreground">{title}</h3>
      {body && <p className="mt-1 max-w-[420px] text-body wrap-anywhere text-muted-foreground">{body}</p>}
      {alertMessage && (
        <p role="alert" className="mt-2 max-w-[420px] text-meta wrap-anywhere text-destructive">{alertMessage}</p>
      )}
      {actions.length > 0 && (
        <div className="mt-4 flex flex-wrap items-center justify-center gap-2">
          {actions.map(({ label, run, disabled, loading }, i) => (
            <Button key={label} variant={i === 0 ? "primary" : "secondary"} onClick={run} disabled={disabled}>
              {loading && <Loader2 className="size-4 animate-spin" />}
              {label}
            </Button>
          ))}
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
  pause,
  onAction,
}: {
  status: BookFileStatus;
  action: "download" | "uploadAgain" | "delete" | null;
  offline: boolean;
  /** Sync is paused: the line says so, and says only Manage account can help. */
  pause?: CloudPause | null;
  onAction: () => void;
}) {
  const { t } = useI18n();
  if (pause) {
    const text = cloudPauseText(pause);
    return (
      <div role="status" aria-live="polite" className="mt-1.5 flex flex-col items-start gap-1 text-meta">
        <span className="inline-flex items-center gap-1.5 font-medium text-destructive">
          <TriangleAlert aria-hidden className="size-3.5 shrink-0" />
          {t(text.title)}
        </span>
        {text.body && <span className="text-muted-foreground">{t(text.body)}</span>}
        <Button size="sm" onClick={() => void openExternalUrl("https://cloud.grimoireapp.org").catch(() => {})}>
          {t("cloud.manage")}
        </Button>
      </div>
    );
  }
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
        {status.kind === "keptLocal" && <Monitor className="size-4 shrink-0" />}
        {(status.kind === "saved" || status.kind === "cloudOnly") && <Cloud className="size-4 shrink-0" />}
        {busy && <Loader2 className="size-3.5 animate-spin" />}
        {t(key)}
      </span>
      {busy && <progress className="h-1 w-28 max-w-full accent-accent" aria-label={t(key)} />}
      {action && (
        <Button size="sm" disabled={offline} onClick={onAction}>
          {action === "delete" ? t("bookLocker.delete") : action === "download" ? t("bookLocker.download") : failed ? t("bookLocker.retry") : t("bookLocker.upload")}
        </Button>
      )}
    </div>
  );
}
