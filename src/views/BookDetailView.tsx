import { useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { useVirtualizer } from "@tanstack/react-virtual";
import { open as openFileDialog, save } from "@tauri-apps/plugin-dialog";
import {
  ArrowLeft,
  ArrowLeftRight,
  ArrowUp,
  BookOpen,
  Bookmark,
  Check,
  CheckCheck,
  CheckSquare,
  Clock,
  Copy,
  Crosshair,
  Download,
  ExternalLink,
  Globe,
  Eye,
  EyeOff,
  FileDown,
  FileUp,
  Folder,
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
  TriangleAlert,
  User,
  WifiOff,
  X,
} from "lucide-react";
import type { Chapter, ChapterSort, ReaderState } from "../api/types";
import { coverUrl, openExternalUrl, rpc } from "../api/client";
import { novelStatusLabel, uniqueGenres } from "../utils/novelMeta";
import { useI18n, type MessageKey } from "../i18n";
import { renderRichText } from "../utils/safeHtml";
import { HeaderBar } from "../components/HeaderBar";
import { SearchPill } from "../components/SearchPill";
import { NewChapterAlertsButton } from "../components/NewChapterAlertsButton";
import { ConfirmDialog } from "../components/ConfirmDialog";
import { ModalDialog } from "../components/ModalDialog";
import { CoverImage } from "../components/CoverImage";
import { ImageLightbox } from "../components/ImageLightbox";
import { MigrateModal } from "../components/MigrateModal";
import { NovelUpdatesSection } from "../components/NovelUpdatesSection";
import { ShareNovelModal } from "../components/ShareNovelModal";
import { useToast } from "../components/Toast";
import { openSourceBrowser } from "../api/sourceBrowser";
import { chapterListEmpty, shouldListChapters, type ChapterListEmpty } from "../utils/chapterListing";

const CHAPTER_SORTS: { id: ChapterSort; label: MessageKey }[] = [
  { id: "NUMBER_ASC", label: "detail.sortNumberAsc" },
  { id: "NUMBER_DESC", label: "detail.sortNumberDesc" },
  { id: "DATE_DESC", label: "detail.sortDateDesc" },
  { id: "DATE_ASC", label: "detail.sortDateAsc" },
];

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
  const chapterDate = useMemo(
    () => new Intl.DateTimeFormat(lang, { month: "short", day: "numeric", year: "numeric" }),
    [lang],
  );
  const [chapterQuery, setChapterQuery] = useState("");
  const [chapterFilter, setChapterFilter] = useState<ChapterFilter>("ALL");
  const [selectMode, setSelectMode] = useState(false);
  const [selectedUrls, setSelectedUrls] = useState<Set<string>>(() => new Set());
  const [lastSelectedIdx, setLastSelectedIdx] = useState<number | null>(null);
  const [showJumpPopover, setShowJumpPopover] = useState(false);
  const [jumpInput, setJumpInput] = useState("");
  const [expandedDesc, setExpandedDesc] = useState(false);
  const [showAllGenres, setShowAllGenres] = useState(false);
  const [showCoverLightbox, setShowCoverLightbox] = useState(false);
  const [showScrollTop, setShowScrollTop] = useState(false);
  const [showRatingPicker, setShowRatingPicker] = useState(false);
  const [showCategoryPicker, setShowCategoryPicker] = useState(false);
  const [showBulkMenu, setShowBulkMenu] = useState(false);
  const [showEditModal, setShowEditModal] = useState(false);
  const [showMigrateModal, setShowMigrateModal] = useState(false);
  const [showShareCard, setShowShareCard] = useState(false);
  const [chapterMenu, setChapterMenu] = useState<{
    x: number;
    y: number;
    chapter: Chapter;
    indexInReadingOrder: number;
  } | null>(null);
  const [confirmDeleteUrls, setConfirmDeleteUrls] = useState<string[] | null>(null);
  const [confirmResetOverrides, setConfirmResetOverrides] = useState(false);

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
    setShowMigrateModal(false);
    setShowShareCard(false);
  }, [bookIdentity]);

  // Reset shift-range anchor whenever the visible chapter list order or membership changes.
  useEffect(() => {
    setLastSelectedIdx(null);
  }, [chapterFilter, chapterQuery, book?.chapterSortOrder, book?.totalChapters]);

  useEffect(() => {
    const close = () => {
      setChapterMenu(null);
      setShowJumpPopover(false);
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== "Escape") return;
      // Let active modals/confirmations handle Escape first.
      if (showEditModal || showMigrateModal || showShareCard || confirmDeleteUrls || confirmResetOverrides || showCoverLightbox) return;
      if (chapterMenu || showRatingPicker || showCategoryPicker || showBulkMenu || showJumpPopover) {
        e.preventDefault();
        e.stopPropagation();
        setChapterMenu(null);
        setShowRatingPicker(false);
        setShowCategoryPicker(false);
        setShowBulkMenu(false);
        setShowJumpPopover(false);
        return;
      }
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
    showRatingPicker,
    showCategoryPicker,
    showBulkMenu,
    showJumpPopover,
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

  // A cover chosen from a file is read and saved by the engine; mirror it into the open editor.
  const savedCover = book?.overrides.customCoverUrl;
  useEffect(() => {
    if (showEditModal && savedCover?.startsWith("data:")) setEditCover(savedCover);
  }, [savedCover, showEditModal]);

  // A novel from another device arrives with no chapters: its first list is fetched when it opens.
  // An ask that fails before the engine answers offers Load chapters instead of waiting on nothing.
  const [listAskFailed, setListAskFailed] = useState<string | null>(null);
  const listInput = book && {
    sourceId: book.sourceId,
    totalChapters: book.totalChapters,
    installedSource: state.sources.find((s) => s.sourceId === book.sourceId)?.name ?? null,
    offline: state.offline,
    listing: book.chapterListing,
    askFailed: listAskFailed === bookIdentity,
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

  if (!book) return null;

  // Sources often repeat genres, sometimes with different casing.
  const genres = uniqueGenres(book.novel.genres);
  const sourceInfo = state.sources.find((s) => s.sourceId === book.sourceId);
  const isLocal = book.sourceId === "0";
  const bookSource = state.sources.find((s) => s.sourceId === book.sourceId);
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
  const categoryName = state.categories.find((c) => c.id === book.categoryId)?.name ?? null;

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

  const unreadReadableUrls = orderedChapters
    .filter((c) => !c.locked && !c.read)
    .map((c) => c.url);
  const undownloadedUnreadUrls = orderedChapters
    .filter((c) => !c.locked && !c.read && !c.downloaded)
    .map((c) => c.url);
  const allReadableUrls = orderedChapters.filter((c) => !c.locked).map((c) => c.url);
  const allDownloadedUrls = orderedChapters.filter((c) => c.downloaded).map((c) => c.url);

  return (
    <div className="relative flex h-full flex-col">
      <HeaderBar
        left={
          <div className="flex min-w-0 items-center gap-2.5">
            <button
              type="button"
              aria-label={t("common.back")}
              onClick={() => rpc("back")}
              className="flex h-8 w-8 shrink-0 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
            >
              <ArrowLeft className="h-4 w-4" />
            </button>
            <span
              data-tauri-drag-region
              className="truncate text-[14px] font-medium text-[var(--text-primary)]"
            >
              {book.novel.title}
            </span>
          </div>
        }
        right={
          <div className="flex items-center gap-1.5">
            {book.downloadedCount > 0 && (
              <button type="button" title={t("detail.exportEpub")} aria-label={t("detail.exportEpub")}
                disabled={state.busy}
                onClick={async () => {
                  const title = book.novel.title.replace(/[<>:"/\\|?*]/g, "").trim().slice(0, 100) || "Grimoire book";
                  const path = await save({ defaultPath: `${title}.epub`, filters: [{ name: "EPUB", extensions: ["epub"] }] });
                  if (path) await rpc("exportEpub", { path });
                }}
                className="flex h-8 w-8 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:border-[var(--border-strong)] disabled:opacity-40">
                <FileDown className="h-3.5 w-3.5" />
              </button>
            )}
            <button
              type="button"
              title={t("detail.editMetadataCover")}
              onClick={openEditModal}
              className="flex h-8 w-8 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
            >
              <Pencil className="h-3.5 w-3.5" />
            </button>
            {!isLocal && <button
              type="button"
              title={
                state.offline
                  ? t("detail.goOnlineToRefresh")
                  : !sourceInfo
                    ? t("detail.sourceUninstalled")
                    : t("detail.refreshFromSource")
              }
              disabled={state.offline || !sourceInfo || state.busy || Boolean(book.chapterListing?.loading)}
              onClick={() => rpc("refreshBook")}
              className="flex h-8 w-8 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)] disabled:opacity-40"
            >
              <RefreshCw className={`h-3.5 w-3.5 ${state.busy || book.chapterListing?.loading ? "animate-spin" : ""}`} />
            </button>}
          </div>
        }
      />

      <div
        ref={scrollRef}
        onScroll={(e) => {
          const top = e.currentTarget.scrollTop;
          if (top > 480 !== showScrollTop) setShowScrollTop(top > 480);
        }}
        className="relative flex-1 overflow-y-auto animate-view-enter"
        onClick={() => {
          if (showRatingPicker) setShowRatingPicker(false);
          if (showCategoryPicker) setShowCategoryPicker(false);
          if (showBulkMenu) setShowBulkMenu(false);
        }}
      >
        <div className="mx-auto max-w-[920px] px-7 py-6">
          {state.exportNotice && <p role="status" className="mb-4 text-sm text-[var(--text-secondary)]">{state.exportNotice}</p>}
          {/* Editorial hero */}
          <div className="flex flex-col gap-6 sm:flex-row">
            <button
              type="button"
              disabled={!cover}
              onClick={() => cover && setShowCoverLightbox(true)}
              title={cover ? t("detail.viewFullCover") : undefined}
              className="group relative h-[228px] w-[152px] shrink-0 overflow-hidden rounded-xl border border-[var(--border-strong)] bg-[var(--bg-surface)] shadow-md transition-transform duration-150 enabled:cursor-zoom-in enabled:hover:scale-[1.015] disabled:cursor-default"
            >
              <CoverImage src={cover} alt={book.novel.title} iconClassName="h-8 w-8 opacity-40" loading="eager" />
            </button>

            <div className="flex min-w-0 flex-1 flex-col justify-between py-0.5">
              <div>
                <h1 className="select-text text-[24px] font-semibold leading-tight tracking-[-0.02em] text-[var(--text-primary)]">
                  {book.novel.title}
                </h1>

                <div className="mt-2.5 flex flex-wrap items-center gap-2 text-[12px] text-[var(--text-secondary)]">
                  {book.novel.author && (
                    <span className="inline-flex items-center gap-1 rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2.5 py-0.5">
                      <User className="h-3 w-3 text-[var(--text-muted)]" />
                      {book.novel.author}
                    </span>
                  )}
                  <span className="rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2.5 py-0.5">
                    {novelStatusLabel(book.novel.status) ?? t("status.unknown")}
                  </span>
                  <span className="rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2.5 py-0.5">
                    {sourceName}
                  </span>
                  <span className="rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2.5 py-0.5 tabular-nums">
                    {t("detail.readOf", { read: book.readCount, total: book.totalChapters - book.lockedCount })}
                  </span>
                  {book.lockedCount > 0 && (
                    <span className="inline-flex items-center gap-1 rounded-full border border-[var(--premium-gold)]/30 bg-[var(--premium-gold-soft)] px-2.5 py-0.5 text-[var(--premium-gold)] tabular-nums">
                      <Lock className="h-3 w-3" />
                      {t("detail.lockedCount", { count: book.lockedCount })}
                    </span>
                  )}
                </div>

                {genres.length > 0 && (
                  <div className="mt-3 flex flex-wrap gap-1.5">
                    {(showAllGenres ? genres : genres.slice(0, 12)).map((genre) => (
                      <span
                        key={genre}
                        className="rounded-md bg-[var(--row-hover)] px-2 py-0.5 text-[11px] text-[var(--text-secondary)]"
                      >
                        {genre}
                      </span>
                    ))}
                    {genres.length > 12 && (
                      <button
                        type="button"
                        onClick={() => setShowAllGenres((v) => !v)}
                        className="rounded-md bg-[var(--accent-soft)] px-2 py-0.5 text-[11px] font-medium text-[var(--accent)] transition-opacity hover:opacity-85"
                      >
                        {showAllGenres ? t("detail.showLess") : t("detail.moreGenres", { count: genres.length - 12 })}
                      </button>
                    )}
                  </div>
                )}
              </div>

              {/* Action row matching Android NovelActionRow */}
              <div className="mt-5 flex flex-wrap items-center gap-2">
                {startChapter && (
                  <button
                    type="button"
                    disabled={!canReadTarget}
                    onClick={() => rpc("read", { chapterUrl: startChapter.url })}
                    className="inline-flex h-9 items-center gap-2 rounded-full bg-[var(--accent)] px-5 text-[13px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90 active:scale-[0.98] disabled:opacity-40"
                  >
                    <Play className="h-3.5 w-3.5 fill-current" />
                    {book.readCount > 0 || resumeChapter ? t("detail.continueReading") : t("detail.startReading")}
                  </button>
                )}

                <button
                  type="button"
                  onClick={() => rpc("favorite")}
                  className={`inline-flex h-9 items-center gap-2 rounded-full border px-4 text-[13px] font-medium transition-colors ${
                    book.favorite
                      ? "border-[var(--accent)]/40 bg-[var(--accent-soft)] text-[var(--accent)]"
                      : "border-[var(--border-strong)] bg-[var(--bg-surface)] text-[var(--text-primary)] hover:bg-[var(--bg-surface-hover)]"
                  }`}
                >
                  <Bookmark className={`h-3.5 w-3.5 ${book.favorite ? "fill-current" : ""}`} />
                  {book.favorite ? t("detail.inLibrary") : t("detail.addToLibrary")}
                </button>

                {book.favorite && !isLocal && <NewChapterAlertsButton book={book} />}

                {/* Category pill */}
                {state.categories.length > 0 && (
                  <div className="relative" onClick={(e) => e.stopPropagation()}>
                    <button
                      type="button"
                      onClick={() => {
                        setShowCategoryPicker((v) => !v);
                        setShowRatingPicker(false);
                      }}
                      className="inline-flex h-9 items-center gap-1.5 rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3.5 text-[12.5px] font-medium text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
                    >
                      <Folder className="h-3.5 w-3.5" />
                      {categoryName ?? t("detail.category")}
                    </button>
                    {showCategoryPicker && (
                      <div className="absolute left-0 top-11 z-30 w-[190px] rounded-xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] p-1.5 text-[12.5px] shadow-2xl">
                        <button
                          type="button"
                          onClick={() => {
                            setShowCategoryPicker(false);
                            rpc("setBookCategory", {
                              sourceId: book.sourceId,
                              novelUrl: book.novelUrl,
                              categoryId: null,
                            });
                          }}
                          className={`flex w-full items-center justify-between rounded-lg px-2.5 py-1.5 text-left hover:bg-[var(--row-hover)] ${
                            book.categoryId == null ? "font-medium text-[var(--accent)]" : ""
                          }`}
                        >
                          <span>{t("detail.uncategorized")}</span>
                          {book.categoryId == null && <Check className="h-3.5 w-3.5" />}
                        </button>
                        {state.categories.map((cat) => (
                          <button
                            key={cat.id}
                            type="button"
                            onClick={() => {
                              setShowCategoryPicker(false);
                              rpc("setBookCategory", {
                                sourceId: book.sourceId,
                                novelUrl: book.novelUrl,
                                categoryId: cat.id,
                              });
                            }}
                            className={`flex w-full items-center justify-between rounded-lg px-2.5 py-1.5 text-left hover:bg-[var(--row-hover)] ${
                              book.categoryId === cat.id ? "font-medium text-[var(--accent)]" : ""
                            }`}
                          >
                            <span className="truncate">{cat.name}</span>
                            {book.categoryId === cat.id && <Check className="h-3.5 w-3.5" />}
                          </button>
                        ))}
                      </div>
                    )}
                  </div>
                )}

                {/* 1-10 User rating picker */}
                <div className="relative" onClick={(e) => e.stopPropagation()}>
                  <button
                    type="button"
                    onClick={() => {
                      setShowRatingPicker((v) => !v);
                      setShowCategoryPicker(false);
                    }}
                    className={`inline-flex h-9 items-center gap-1.5 rounded-full border px-3.5 text-[12.5px] font-medium transition-colors ${
                      book.userRating != null
                        ? "border-[var(--premium-gold)]/40 bg-[var(--premium-gold-soft)] text-[var(--premium-gold)]"
                        : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
                    }`}
                  >
                    <Star className={`h-3.5 w-3.5 ${book.userRating != null ? "fill-current" : ""}`} />
                    {book.userRating != null ? t("detail.ratingOutOf", { rating: book.userRating }) : t("detail.rate")}
                  </button>
                  {showRatingPicker && (
                    <div className="absolute left-0 top-11 z-30 w-[236px] rounded-xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] p-3 shadow-2xl">
                      <div className="flex items-center justify-between text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
                        <span>{t("detail.yourRating")}</span>
                        {book.userRating != null && (
                          <button
                            type="button"
                            onClick={() => {
                              setShowRatingPicker(false);
                              rpc("setBookRating", {
                                sourceId: book.sourceId,
                                novelUrl: book.novelUrl,
                                rating: null,
                              });
                            }}
                            className="text-[var(--danger)] hover:underline"
                          >
                            {t("common.clear")}
                          </button>
                        )}
                      </div>
                      <div className="mt-2 grid grid-cols-5 gap-1.5">
                        {[1, 2, 3, 4, 5, 6, 7, 8, 9, 10].map((score) => (
                          <button
                            key={score}
                            type="button"
                            onClick={() => {
                              setShowRatingPicker(false);
                              rpc("setBookRating", {
                                sourceId: book.sourceId,
                                novelUrl: book.novelUrl,
                                rating: score,
                              });
                            }}
                            className={`h-8 rounded-lg border text-[12.5px] font-semibold tabular-nums transition-colors ${
                              book.userRating === score
                                ? "border-amber-400 bg-amber-400/20 text-amber-300"
                                : "border-[var(--border-hairline)] bg-[var(--bg-surface)] hover:border-[var(--border-strong)]"
                            }`}
                          >
                            {score}
                          </button>
                        ))}
                      </div>
                    </div>
                  )}
                </div>

                {/* Migrate novel to another installed source */}
                {!isLocal && state.sources.some((s) => s.sourceId !== book.sourceId) && (
                  <button
                    type="button"
                    disabled={state.offline}
                    title={state.offline ? t("detail.goOnlineToMigrate") : t("detail.migrateToAnother")}
                    aria-label={t("detail.migrateToAnother")}
                    onClick={() => setShowMigrateModal(true)}
                    className="inline-flex h-9 items-center gap-1.5 rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3.5 text-[12.5px] font-medium text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)] disabled:opacity-40"
                  >
                    <ArrowLeftRight className="h-3.5 w-3.5" />
                    {t("detail.migrate")}
                  </button>
                )}

                <button
                  type="button"
                  title={t("detail.shareCard")}
                  aria-label={t("detail.shareCard")}
                  onClick={() => setShowShareCard(true)}
                  className="flex h-9 w-9 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
                >
                  <Share2 className="h-3.5 w-3.5" />
                </button>

                {/* External source URL actions for web novels */}
                {!isLocal && /^https?:\/\//i.test(book.novelUrl) && (
                  <>
                    {bookSource?.web && (
                      <button
                        type="button"
                        title={t("detail.openInBrowserWindow")}
                        aria-label={t("detail.openInBrowserWindow")}
                        disabled={state.offline}
                        onClick={() => {
                          const web = bookSource.web!;
                          openSourceBrowser({
                            url: book.novelUrl,
                            title: book.novel.title,
                            sites: [web.site],
                            purpose: "browse",
                            label: bookSource.name,
                          }).catch((err) => showToast(String(err), "error"));
                        }}
                        className="flex h-9 w-9 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)] disabled:opacity-40"
                      >
                        <Globe className="h-3.5 w-3.5" />
                      </button>
                    )}
                    <button
                      type="button"
                      title={t("common.openInBrowser")}
                      aria-label={t("common.openInBrowser")}
                      onClick={() => void openExternalUrl(book.novelUrl).catch(() => {})}
                      className="flex h-9 w-9 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
                    >
                      <ExternalLink className="h-3.5 w-3.5" />
                    </button>
                    <button
                      type="button"
                      title={t("detail.copySourceUrl")}
                      aria-label={t("detail.copySourceUrl")}
                      onClick={() => {
                        void navigator.clipboard
                          .writeText(book.novelUrl)
                          .then(() => showToast(t("detail.copiedUrl"), "success"))
                          .catch(() => showToast(t("detail.copyFailed"), "error"));
                      }}
                      className="flex h-9 w-9 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
                    >
                      <Copy className="h-3.5 w-3.5" />
                    </button>
                  </>
                )}
              </div>
            </div>
          </div>

          {/* Description */}
          {book.novel.description && (
            <div className="mt-6 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/55 p-4">
              <div
                className={`select-text whitespace-pre-line text-[13.5px] leading-relaxed text-[var(--text-secondary)] ${
                  expandedDesc ? "" : "line-clamp-4"
                }`}
              >
                {renderRichText(book.novel.description)}
              </div>
              {book.novel.description.length > 260 && (
                <button
                  type="button"
                  onClick={() => setExpandedDesc((v) => !v)}
                  className="mt-2 text-[12px] font-medium text-[var(--accent)] hover:underline"
                >
                  {expandedDesc ? t("detail.showLess") : t("detail.readMore")}
                </button>
              )}
            </div>
          )}

          <NovelUpdatesSection state={state} book={book} coverBaseUrl={coverBaseUrl} />

          {/* Chapters header + search + 4-way sort + bulk actions */}
          <div className="mt-7">
            <div className="flex flex-wrap items-center gap-2.5 border-b border-[var(--border-hairline)] pb-3">
              <div className="flex items-baseline gap-2 mr-auto">
                <h2 className="text-[14px] font-semibold text-[var(--text-primary)]">
                  {t("detail.chapters")}
                </h2>
                <span className="text-[12px] tabular-nums text-[var(--text-muted)]">
                  {displayedChapters.length}
                  {displayedChapters.length !== book.totalChapters ? ` / ${book.totalChapters}` : ""}
                  {book.downloadedCount > 0 ? ` · ${book.downloadedCount} saved` : ""}
                </span>
              </div>

              <SearchPill
                value={chapterQuery}
                onChange={setChapterQuery}
                placeholder={t("detail.filterChapters")}
                className="w-[185px] !h-8"
              />

              {book.resumeChapterUrl && (
                <button
                  type="button"
                  title={t("detail.jumpToCurrent")}
                  aria-label={t("detail.jumpToCurrent")}
                  onClick={() => {
                    const idx = displayedChapters.findIndex((c) => c.url === book.resumeChapterUrl);
                    if (idx >= 0) {
                      virtualizer.scrollToIndex(idx, { align: "center" });
                    } else {
                      showToast(t("detail.clearFilterToLocate"), "info");
                    }
                  }}
                  className="flex h-8 w-8 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--accent)]"
                >
                  <Crosshair className="h-3.5 w-3.5" />
                </button>
              )}

              {/* Jump to chapter # popover */}
              {book.totalChapters > 10 && (
                <div className="relative" onClick={(e) => e.stopPropagation()}>
                  <button
                    type="button"
                    title={t("detail.jumpToNumber")}
                    aria-label={t("detail.jumpToNumber")}
                    aria-expanded={showJumpPopover}
                    onClick={() => setShowJumpPopover((v) => !v)}
                    className={`flex h-8 w-8 items-center justify-center rounded-full border transition-colors ${
                      showJumpPopover
                        ? "border-[var(--accent)]/50 bg-[var(--accent-soft)] text-[var(--accent)]"
                        : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
                    }`}
                  >
                    <Hash className="h-3.5 w-3.5" />
                  </button>
                  {showJumpPopover && (
                    <form
                      onSubmit={(e) => {
                        e.preventDefault();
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
                      }}
                      className="absolute right-0 top-10 z-30 flex w-[210px] items-center gap-1.5 rounded-xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] p-2 shadow-2xl"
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
                        className="h-7 min-w-0 flex-1 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2 text-[12px] text-[var(--text-primary)] focus:border-[var(--accent)] focus:outline-none"
                      />
                      <button
                        type="submit"
                        className="h-7 shrink-0 rounded-lg bg-[var(--accent)] px-2.5 text-[11.5px] font-medium text-[var(--accent-fg)]"
                      >
                        {t("detail.go")}
                      </button>
                    </form>
                  )}
                </div>
              )}

              {/* Toggle multi-select mode */}
              <button
                type="button"
                title={selectMode ? t("detail.exitSelection") : t("detail.selectMultiple")}
                aria-label={selectMode ? t("detail.exitSelection") : t("detail.selectMultiple")}
                aria-pressed={selectMode}
                onClick={() => {
                  setSelectMode((v) => {
                    if (v) {
                      setSelectedUrls(new Set());
                      setLastSelectedIdx(null);
                    }
                    return !v;
                  });
                }}
                className={`inline-flex h-8 items-center gap-1.5 rounded-full border px-2.5 text-[12px] font-medium transition-colors ${
                  selectMode
                    ? "border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]"
                    : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
                }`}
              >
                <CheckSquare className="h-3.5 w-3.5" />
                {selectMode ? "Selecting" : "Select"}
              </button>

              <select
                aria-label={t("detail.sortChapters")}
                value={book.chapterSortOrder}
                onChange={(e) =>
                  rpc("setBookChapterSort", {
                    sourceId: book.sourceId,
                    novelUrl: book.novelUrl,
                    sort: e.target.value,
                  })
                }
                className="h-8 rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3 text-[12px] text-[var(--text-secondary)] focus:border-[var(--accent)] focus:outline-none"
              >
                {CHAPTER_SORTS.map((s) => (
                  <option key={s.id} value={s.id} className="bg-[var(--bg-canvas)]">
                    {t(s.label)}
                  </option>
                ))}
              </select>

              {/* Bulk actions menu */}
              <div className="relative" onClick={(e) => e.stopPropagation()}>
                <button
                  type="button"
                  title={t("detail.bulkActions")}
                  onClick={() => setShowBulkMenu((v) => !v)}
                  className="flex h-8 w-8 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
                >
                  <MoreHorizontal className="h-4 w-4" />
                </button>
                {showBulkMenu && (
                  <div className="absolute right-0 top-10 z-30 w-[210px] rounded-xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] p-1.5 text-[12.5px] shadow-2xl">
                    <button
                      type="button"
                      disabled={state.offline || !sourceInfo || undownloadedUnreadUrls.length === 0 || state.busy}
                      onClick={() => {
                        setShowBulkMenu(false);
                        rpc("downloadChapters", { chapterUrls: undownloadedUnreadUrls.slice(0, 5) });
                      }}
                      className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-left hover:bg-[var(--row-hover)] disabled:opacity-40"
                    >
                      <Download className="h-3.5 w-3.5 text-[var(--accent)]" />
                      {t("detail.downloadNext", { count: 5 })}
                    </button>
                    <button
                      type="button"
                      disabled={state.offline || !sourceInfo || undownloadedUnreadUrls.length === 0 || state.busy}
                      onClick={() => {
                        setShowBulkMenu(false);
                        rpc("downloadChapters", { chapterUrls: undownloadedUnreadUrls });
                      }}
                      className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-left hover:bg-[var(--row-hover)] disabled:opacity-40"
                    >
                      <Download className="h-3.5 w-3.5 text-[var(--accent)]" />
                      {t("detail.downloadAllUnread", { count: undownloadedUnreadUrls.length })}
                    </button>
                    <div className="my-1 border-t border-[var(--border-hairline)]" />
                    <button
                      type="button"
                      disabled={unreadReadableUrls.length === 0}
                      onClick={() => {
                        setShowBulkMenu(false);
                        rpc("markChaptersRead", { chapterUrls: unreadReadableUrls, read: true });
                      }}
                      className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-left hover:bg-[var(--row-hover)] disabled:opacity-40"
                    >
                      <CheckCheck className="h-3.5 w-3.5" />
                      {t("detail.markAllRead")}
                    </button>
                    <button
                      type="button"
                      disabled={book.readCount === 0}
                      onClick={() => {
                        setShowBulkMenu(false);
                        rpc("markChaptersRead", { chapterUrls: allReadableUrls, read: false });
                      }}
                      className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-left hover:bg-[var(--row-hover)] disabled:opacity-40"
                    >
                      <EyeOff className="h-3.5 w-3.5" />
                      {t("detail.markAllUnread")}
                    </button>
                    {!isLocal && allDownloadedUrls.length > 0 && (
                      <>
                        <div className="my-1 border-t border-[var(--border-hairline)]" />
                        <button
                          type="button"
                          onClick={() => {
                            setShowBulkMenu(false);
                            setConfirmDeleteUrls(allDownloadedUrls);
                          }}
                          className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-left text-[var(--danger)] hover:bg-[var(--danger-soft)]"
                        >
                          <Trash2 className="h-3.5 w-3.5" />
                          {t("detail.deleteAllDownloads")}
                        </button>
                      </>
                    )}
                  </div>
                )}
              </div>
            </div>

            {/* Chapter filter pills & multi-select helper bar */}
            <div className="flex flex-wrap items-center justify-between gap-2 border-b border-[var(--border-hairline)] py-2">
              <div className="flex flex-wrap items-center gap-1.5">
                {(
                  [
                    ["ALL", t("detail.filterAll"), book.totalChapters],
                    ["UNREAD", t("detail.filterUnread"), book.unreadCount],
                    ["DOWNLOADED", t("detail.filterDownloaded"), book.downloadedCount],
                    ...(book.lockedCount > 0 ? [["LOCKED", t("detail.filterLocked"), book.lockedCount] as const] : []),
                  ] as readonly (readonly [ChapterFilter, string, number])[]
                ).map(([id, label, count]) => (
                  <button
                    key={id}
                    type="button"
                    aria-pressed={chapterFilter === id}
                    onClick={() => setChapterFilter(id)}
                    className={`inline-flex h-6.5 items-center gap-1.5 rounded-full border px-2.5 text-[11.5px] font-medium transition-colors ${
                      chapterFilter === id
                        ? "border-[var(--accent)]/60 bg-[var(--accent-soft)] text-[var(--accent)]"
                        : "border-[var(--border-hairline)] bg-[var(--bg-surface)]/70 text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                    }`}
                  >
                    <span>{label}</span>
                    <span className="tabular-nums text-[10.5px] opacity-75">{count}</span>
                  </button>
                ))}
              </div>

              {selectMode && (
                <div className="flex flex-wrap items-center gap-1.5 text-[11.5px]">
                  <span className="font-medium tabular-nums text-[var(--accent)]">
                    {t("common.selectedCount", { count: selectedUrls.size })}
                  </span>
                  <button
                    type="button"
                    onClick={() => {
                      const selectable = displayedChapters.filter((c) => !c.locked).map((c) => c.url);
                      setSelectedUrls(new Set(selectable));
                    }}
                    className="rounded-md px-2 py-0.5 text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
                  >
                    {t("common.selectAll")}
                  </button>
                  {lastSelectedIdx != null && lastSelectedIdx < displayedChapters.length && (
                    <>
                      <button
                        type="button"
                        onClick={() => {
                          setSelectedUrls((prev) => {
                            const next = new Set(prev);
                            for (let i = 0; i <= lastSelectedIdx; i++) {
                              if (!displayedChapters[i].locked) next.add(displayedChapters[i].url);
                            }
                            return next;
                          });
                        }}
                        className="rounded-md px-2 py-0.5 text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
                      >
                        {t("detail.selectAbove")}
                      </button>
                      <button
                        type="button"
                        onClick={() => {
                          setSelectedUrls((prev) => {
                            const next = new Set(prev);
                            for (let i = lastSelectedIdx; i < displayedChapters.length; i++) {
                              if (!displayedChapters[i].locked) next.add(displayedChapters[i].url);
                            }
                            return next;
                          });
                        }}
                        className="rounded-md px-2 py-0.5 text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
                      >
                        {t("detail.selectBelow")}
                      </button>
                    </>
                  )}
                  {selectedUrls.size > 0 && (
                    <button
                      type="button"
                      onClick={() => {
                        setSelectedUrls(new Set());
                        setLastSelectedIdx(null);
                      }}
                      className="rounded-md px-2 py-0.5 text-[var(--text-muted)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
                    >
                      {t("common.clear")}
                    </button>
                  )}
                </div>
              )}
            </div>

            {listEmpty && (
              <ChapterListEmptyState
                empty={listEmpty}
                onRetry={() => askForChapters(true)}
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

                return (
                  <div
                    key={item.key}
                    data-index={item.index}
                    ref={virtualizer.measureElement}
                    style={{
                      position: "absolute",
                      top: 0,
                      left: 0,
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
                    className={`group flex items-center gap-2.5 border-b border-[var(--border-hairline)] px-2 py-2 transition-colors ${
                      isSelected
                        ? "bg-[var(--accent-soft)]/70"
                        : readable || selectMode
                          ? "hover:bg-[var(--row-hover)]"
                          : "opacity-45"
                    }`}
                  >
                    {selectMode && (
                      <button
                        type="button"
                        disabled={ch.locked}
                        aria-label={isSelected ? t("detail.deselectNamed", { name: ch.name }) : t("detail.selectNamed", { name: ch.name })}
                        onClick={(e) => toggleSelectRow(e.shiftKey)}
                        className="flex h-6 w-6 shrink-0 items-center justify-center rounded text-[var(--accent)] disabled:opacity-25"
                      >
                        {isSelected ? (
                          <CheckSquare className="h-4 w-4" />
                        ) : (
                          <Square className="h-4 w-4 text-[var(--text-muted)]" />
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
                      className="min-w-0 flex-1 text-left disabled:cursor-not-allowed"
                    >
                      <div
                        className={`truncate text-[13.5px] ${
                          ch.locked
                            ? "text-[var(--premium-gold)]"
                            : isResume
                              ? "font-medium text-[var(--accent)]"
                              : ch.read
                                ? "text-[var(--text-muted)]"
                                : "text-[var(--text-primary)]"
                        }`}
                      >
                        {ch.name}
                      </div>
                      {dateStr && (
                        <div className="text-[11px] text-[var(--text-muted)]">{dateStr}</div>
                      )}
                    </button>

                    {/* Quick per-chapter actions */}
                    {ch.locked ? (
                      <Lock className="mr-1 h-3.5 w-3.5 shrink-0 text-[var(--premium-gold)]" />
                    ) : (
                      <div className="flex shrink-0 items-center gap-1">
                        <button
                          type="button"
                          title={ch.read ? t("detail.markUnread") : t("detail.markRead")}
                          onClick={() =>
                            rpc("markChaptersRead", { chapterUrls: [ch.url], read: !ch.read })
                          }
                          className={`flex h-7 w-7 items-center justify-center rounded-full transition-colors ${
                            ch.read
                              ? "text-[var(--text-muted)] hover:bg-[var(--row-active)] hover:text-[var(--text-primary)]"
                              : "opacity-0 group-hover:opacity-100 text-[var(--text-secondary)] hover:bg-[var(--row-active)] hover:text-[var(--accent)]"
                          }`}
                        >
                          {ch.read ? <EyeOff className="h-3.5 w-3.5" /> : <Eye className="h-3.5 w-3.5" />}
                        </button>

                        {(() => {
                          if (ch.downloaded) {
                            return (
                              <button
                                type="button"
                                title={isLocal ? t("detail.savedOffline") : t("detail.savedOfflineDelete")}
                                disabled={isLocal}
                                onClick={() => setConfirmDeleteUrls([ch.url])}
                                className="flex h-7 w-7 items-center justify-center rounded-full text-[var(--accent)] hover:bg-[var(--danger-soft)] hover:text-[var(--danger)]"
                              >
                                <Check className="h-3.5 w-3.5" />
                              </button>
                            );
                          }
                          if (ch.queueStatus === "DOWNLOADING") {
                            return (
                              <span
                                title={t("detail.downloading")}
                                className="flex h-7 w-7 items-center justify-center text-[var(--accent)]"
                              >
                                <Loader2 className="h-3.5 w-3.5 animate-spin" />
                              </span>
                            );
                          }
                          if (ch.queueStatus === "QUEUED") {
                            return (
                              <span
                                title={t("detail.queued")}
                                className="flex h-7 w-7 items-center justify-center text-[var(--text-muted)]"
                              >
                                <Clock className="h-3.5 w-3.5" />
                              </span>
                            );
                          }
                          return (
                            <button
                              type="button"
                              title={ch.queueStatus === "FAILED" ? t("detail.downloadFailedRetry") : t("detail.downloadChapter")}
                              disabled={state.offline || !sourceInfo || state.busy}
                              onClick={() => rpc("downloadChapters", { chapterUrls: [ch.url] })}
                              className={`flex h-7 w-7 items-center justify-center rounded-full transition-opacity hover:bg-[var(--row-active)] disabled:opacity-20 ${
                                ch.queueStatus === "FAILED"
                                  ? "text-[var(--danger)] opacity-100"
                                  : "text-[var(--text-muted)] opacity-0 group-hover:opacity-100 hover:text-[var(--text-primary)]"
                              }`}
                            >
                              <Download className="h-3.5 w-3.5" />
                            </button>
                          );
                        })()}
                      </div>
                    )}
                  </div>
                );
              })}
            </div>
          </div>
        </div>
      </div>

      {/* Chapter right-click menu */}
      {chapterMenu && (
        <div
          style={{
            left: Math.min(chapterMenu.x, window.innerWidth - 220),
            top: Math.min(chapterMenu.y, window.innerHeight - 170),
          }}
          onClick={(e) => e.stopPropagation()}
          className="fixed z-50 w-[210px] rounded-xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] p-1.5 text-[12.5px] shadow-2xl"
        >
          <button
            type="button"
            onClick={() => {
              const ch = chapterMenu.chapter;
              setChapterMenu(null);
              rpc("markChaptersRead", { chapterUrls: [ch.url], read: !ch.read });
            }}
            className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-left hover:bg-[var(--row-hover)]"
          >
            {chapterMenu.chapter.read ? <EyeOff className="h-3.5 w-3.5" /> : <Eye className="h-3.5 w-3.5" />}
            {chapterMenu.chapter.read ? t("detail.markUnread") : t("detail.markRead")}
          </button>

          {chapterMenu.indexInReadingOrder > 0 && (
            <button
              type="button"
              onClick={() => {
                const prevUrls = orderedChapters
                  .slice(0, chapterMenu.indexInReadingOrder + 1)
                  .filter((c) => !c.locked)
                  .map((c) => c.url);
                setChapterMenu(null);
                rpc("markChaptersRead", { chapterUrls: prevUrls, read: true });
              }}
              className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-left hover:bg-[var(--row-hover)]"
            >
              <CheckCheck className="h-3.5 w-3.5" />
              {t("detail.markPreviousRead")}
            </button>
          )}

          {!isLocal && (chapterMenu.chapter.downloaded ? (
            <button
              type="button"
              onClick={() => {
                const url = chapterMenu.chapter.url;
                setChapterMenu(null);
                setConfirmDeleteUrls([url]);
              }}
              className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-left text-[var(--danger)] hover:bg-[var(--danger-soft)]"
            >
              <Trash2 className="h-3.5 w-3.5" />
              {t("detail.deleteDownload")}
            </button>
          ) : (
            <button
              type="button"
              disabled={state.offline || !sourceInfo || state.busy}
              onClick={() => {
                const url = chapterMenu.chapter.url;
                setChapterMenu(null);
                rpc("downloadChapters", { chapterUrls: [url] });
              }}
              className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-left hover:bg-[var(--row-hover)] disabled:opacity-40"
            >
              <Download className="h-3.5 w-3.5 text-[var(--accent)]" />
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
                className="text-[12.5px] font-medium text-[var(--danger)] hover:underline"
              >
                {t("detail.resetOverrides")}
              </button>
              <div className="flex gap-2">
                <button
                  type="button"
                  onClick={cancelEdit}
                  disabled={readingCoverFile}
                  className="h-8 rounded-full border border-[var(--border-strong)] px-3.5 text-[12.5px] hover:bg-[var(--row-hover)] disabled:opacity-40"
                >
                  {t("common.cancel")}
                </button>
                <button
                  type="button"
                  onClick={saveOverrides}
                  disabled={readingCoverFile}
                  className="h-8 rounded-full bg-[var(--accent)] px-4 text-[12.5px] font-medium text-[var(--accent-fg)] hover:opacity-90 disabled:opacity-40"
                >
                  {t("common.save")}
                </button>
              </div>
            </>
          }
        >
          <div className="flex flex-col gap-3.5 text-[12.5px]">
            <p className="text-[12px] text-[var(--text-secondary)]">
              {t("detail.editHint")}
            </p>
            <label className="flex flex-col gap-1">
              <span className="text-[var(--text-secondary)]">{t("detail.fieldTitle")}</span>
              <input
                value={editTitle}
                onChange={(e) => setEditTitle(e.target.value)}
                placeholder={book.sourceNovel.title}
                className="h-9 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-canvas)] px-3 focus:border-[var(--accent)] focus:outline-none"
              />
            </label>
            <label className="flex flex-col gap-1">
              <span className="text-[var(--text-secondary)]">{t("detail.fieldAuthor")}</span>
              <input
                value={editAuthor}
                onChange={(e) => setEditAuthor(e.target.value)}
                placeholder={book.sourceNovel.author ?? t("detail.unknown")}
                className="h-9 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-canvas)] px-3 focus:border-[var(--accent)] focus:outline-none"
              />
            </label>
            <label className="flex flex-col gap-1">
              <span className="text-[var(--text-secondary)]">{t("detail.fieldStatus")}</span>
              <select
                value={editStatus}
                onChange={(e) => setEditStatus(e.target.value)}
                className="h-9 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-canvas)] px-3 focus:border-[var(--accent)] focus:outline-none"
              >
                <option value="">
                  {t("detail.sourceDefault", { status: novelStatusLabel(book.sourceNovel.status) ?? t("status.unknown") })}
                </option>
                <option value="ONGOING">{t("status.ongoing")}</option>
                <option value="COMPLETED">{t("status.completed")}</option>
                <option value="ON_HIATUS">{t("status.onHiatus")}</option>
                <option value="CANCELLED">{t("status.cancelled")}</option>
                <option value="UNKNOWN">{t("status.unknown")}</option>
              </select>
            </label>
            <label className="flex flex-col gap-1">
              <span className="text-[var(--text-secondary)]">{t("detail.fieldGenres")}</span>
              <input
                value={editGenres}
                onChange={(e) => setEditGenres(e.target.value)}
                placeholder={book.sourceNovel.genres.join(", ") || t("detail.genresPlaceholder")}
                className="h-9 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-canvas)] px-3 focus:border-[var(--accent)] focus:outline-none"
              />
            </label>
            <div className="flex flex-col gap-1">
              <label htmlFor="custom-cover-url" className="text-[var(--text-secondary)]">{t("detail.customCover")}</label>
              <div className="flex gap-2">
                {editCover.startsWith("data:") ? (
                  <div className="flex h-9 min-w-0 flex-1 items-center gap-2 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-canvas)] px-2">
                    <img src={editCover} alt="" className="h-7 w-5 shrink-0 rounded-sm object-cover" />
                    <span className="truncate text-[var(--text-secondary)]">{t("detail.imageFromFile")}</span>
                  </div>
                ) : (
                  <input
                    id="custom-cover-url"
                    value={editCover}
                    onChange={(e) => setEditCover(e.target.value)}
                    placeholder={book.sourceNovel.thumbnailUrl ?? "https://…"}
                    className="h-9 min-w-0 flex-1 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-canvas)] px-3 focus:border-[var(--accent)] focus:outline-none"
                  />
                )}
                <button
                  type="button"
                  disabled={state.busy || readingCoverFile}
                  onClick={() => void chooseCoverFile()}
                  className="h-9 shrink-0 rounded-lg border border-[var(--border-strong)] px-3 text-[12px] font-medium text-[var(--text-primary)] hover:bg-[var(--row-hover)] disabled:opacity-40"
                >
                  {readingCoverFile ? t("detail.reading") : t("detail.chooseFile")}
                </button>
                {editCover && (
                  <button
                    type="button"
                    onClick={() => setEditCover("")}
                    className="h-9 shrink-0 rounded-lg px-2.5 text-[12px] text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
                  >
                    {t("common.clear")}
                  </button>
                )}
              </div>
            </div>
            <label className="flex flex-col gap-1">
              <span className="text-[var(--text-secondary)]">{t("detail.synopsis")}</span>
              <textarea
                rows={4}
                value={editDesc}
                onChange={(e) => setEditDesc(e.target.value)}
                placeholder={book.sourceNovel.description ?? t("detail.synopsisPlaceholder")}
                className="rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-canvas)] p-3 focus:border-[var(--accent)] focus:outline-none"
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

      {/* Floating bulk selection bar */}
      {selectMode && selectedUrls.size > 0 && (() => {
        const selectedChapters = orderedChapters.filter((c) => selectedUrls.has(c.url) && !c.locked);
        const urls = selectedChapters.map((c) => c.url);
        const downloadable = selectedChapters.filter((c) => !c.downloaded).map((c) => c.url);
        const downloaded = selectedChapters.filter((c) => Boolean(c.downloaded)).map((c) => c.url);
        const finishSelection = () => {
          setSelectMode(false);
          setSelectedUrls(new Set());
          setLastSelectedIdx(null);
        };
        return (
          <div
            role="region"
            aria-label={t("detail.selectionRegion")}
            className="fixed bottom-5 left-1/2 z-30 flex -translate-x-1/2 flex-wrap items-center gap-1.5 rounded-2xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3 py-2 text-[12px] shadow-2xl animate-modal-enter"
          >
            <span className="px-1.5 font-semibold tabular-nums text-[var(--accent)]">
              {t("common.selectedCount", { count: urls.length })}
            </span>
            <div className="mx-1 h-4 w-px bg-[var(--border-hairline)]" />
            <button
              type="button"
              disabled={state.busy || urls.length === 0}
              onClick={() => {
                void rpc("markChaptersRead", { chapterUrls: urls, read: true });
                finishSelection();
              }}
              className="inline-flex h-7.5 items-center gap-1.5 rounded-lg px-2.5 text-[var(--text-primary)] hover:bg-[var(--row-hover)] disabled:opacity-40"
            >
              <CheckCheck className="h-3.5 w-3.5 text-[var(--accent)]" />
              {t("detail.markRead")}
            </button>
            <button
              type="button"
              disabled={state.busy || urls.length === 0}
              onClick={() => {
                void rpc("markChaptersRead", { chapterUrls: urls, read: false });
                finishSelection();
              }}
              className="inline-flex h-7.5 items-center gap-1.5 rounded-lg px-2.5 text-[var(--text-primary)] hover:bg-[var(--row-hover)] disabled:opacity-40"
            >
              <EyeOff className="h-3.5 w-3.5" />
              {t("detail.markUnread")}
            </button>
            {!isLocal && (
              <button
                type="button"
                disabled={state.offline || !sourceInfo || state.busy || downloadable.length === 0}
                onClick={() => {
                  void rpc("downloadChapters", { chapterUrls: downloadable })
                    .then(() => {
                      showToast(t("detail.queuedChapters", { count: downloadable.length }), "success");
                      finishSelection();
                    })
                    .catch(() => {});
                }}
                className="inline-flex h-7.5 items-center gap-1.5 rounded-lg px-2.5 text-[var(--text-primary)] hover:bg-[var(--row-hover)] disabled:opacity-40"
              >
                <Download className="h-3.5 w-3.5 text-[var(--accent)]" />
                {t("detail.downloadCount", { count: downloadable.length })}
              </button>
            )}
            {!isLocal && downloaded.length > 0 && (
              <button
                type="button"
                disabled={state.busy}
                onClick={() => {
                  setConfirmDeleteUrls(downloaded);
                  finishSelection();
                }}
                className="inline-flex h-7.5 items-center gap-1.5 rounded-lg px-2.5 text-[var(--danger)] hover:bg-[var(--danger-soft)] disabled:opacity-40"
              >
                <Trash2 className="h-3.5 w-3.5" />
                {t("detail.deleteCount", { count: downloaded.length })}
              </button>
            )}
            <button
              type="button"
              aria-label={t("detail.clearSelection")}
              onClick={finishSelection}
              className="ml-1 flex h-7 w-7 items-center justify-center rounded-full text-[var(--text-muted)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          </div>
        );
      })()}

      {showScrollTop && (
        <button
          type="button"
          title={t("detail.scrollToTop")}
          aria-label={t("detail.scrollToTop")}
          onClick={() => scrollRef.current?.scrollTo({ top: 0, behavior: "smooth" })}
          className="fixed bottom-6 right-7 z-20 flex h-10 w-10 items-center justify-center rounded-full border border-[var(--border-strong)] bg-[var(--bg-elevated)] text-[var(--text-primary)] shadow-xl transition-transform hover:-translate-y-0.5 hover:border-[var(--accent)] hover:text-[var(--accent)] animate-modal-enter"
        >
          <ArrowUp className="h-4 w-4" />
        </button>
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
}: {
  empty: ChapterListEmpty;
  onRetry: () => void;
  onImport: () => void;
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
      {action && (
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
