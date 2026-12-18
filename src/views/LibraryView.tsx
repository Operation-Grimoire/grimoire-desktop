import { useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { getCurrentWindow } from "@tauri-apps/api/window";
import {
  ArrowDown,
  ArrowUp,
  BarChart3,
  BookCheck,
  BookX,
  Check,
  Cloud,
  CheckSquare,
  ChevronDown,
  Download,
  Eye,
  EyeOff,
  FileUp,
  Folder,
  FolderPlus,
  LayoutGrid,
  Library,
  List,
  Lock,
  MoreHorizontal,
  Pencil,
  Play,
  RotateCcw,
  SearchX,
  SlidersHorizontal,
  Square,
  Star,
  Trash2,
  X,
} from "lucide-react";
import { UNCATEGORIZED_ID, type DesktopCategory, type ReaderState, type SavedBook } from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { HeaderBar } from "../components/HeaderBar";
import { SearchPill } from "../components/SearchPill";
import { SortTrigger } from "../components/SortTrigger";
import { CoverCard } from "../components/CoverCard";
import { EmptyState } from "../components/EmptyState";
import { LibraryUpdateButton } from "../components/LibraryUpdateButton";
import { useHiddenShelves } from "../components/HiddenShelves";
import { ANY_PIN, NEW_PIN } from "../utils/system";
import { OptionSelect } from "../components/OptionSelect";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { IconButton } from "@/components/ui/icon-button";
import { Popover, PopoverContent, PopoverTrigger } from "@/components/ui/popover";
import { ToggleGroup, ToggleGroupItem } from "@/components/ui/toggle-group";
import {
  DropdownMenu,
  DropdownMenuCheckboxItem,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuSeparator,
  DropdownMenuSub,
  DropdownMenuSubContent,
  DropdownMenuSubTrigger,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { LibraryStatsModal } from "../components/LibraryStatsModal";
import { ConfirmDialog } from "../components/ConfirmDialog";
import { ModalDialog } from "../components/ModalDialog";
import { CoverImage } from "../components/CoverImage";
import { useToast } from "../components/Toast";
import { useScrollMemory } from "../utils/scrollMemory";
import { CARD_SIZE_MIN_PX, useDesktopPrefs, type CardSizePreset, type DesktopPrefs } from "../utils/desktopPrefs";
import {
  LIBRARY_SORTS,
  LIBRARY_STATUSES,
  LIBRARY_TYPES,
  RATING_MAX,
  RATING_MIN,
  bookType,
  cycleStatus,
  filterLibrary,
  inLibraryTab,
  nextTriState,
  ratingRangeActive,
  savedTriState,
  statusState,
  totalOf,
  unreadOf,
  type LibrarySort,
  type LibraryStatus,
  type LibraryTab,
  type LibraryTypeFilter,
  type TriState,
} from "../utils/libraryFilters";
import { open } from "@tauri-apps/plugin-dialog";
import { t as translate, useI18n, type MessageKey } from "../i18n";

const LIBRARY_VIEW_KEY = "grimoire.library-view";
const TYPE_LABELS: Record<LibraryTypeFilter, MessageKey> = {
  ALL: "library.typeAll",
  WEB: "library.typeWeb",
  EPUB: "library.typeEpub",
  TXT: "library.typeTxt",
};
const STATUS_LABELS: Record<LibraryStatus, MessageKey> = {
  ONGOING: "status.ongoing",
  COMPLETED: "status.completed",
  ON_HIATUS: "status.onHiatus",
  CANCELLED: "status.cancelled",
  UNKNOWN: "status.unknown",
};
/** Card badges toggled from the Display menu. */
const BADGE_PREFS: [keyof DesktopPrefs & `show${string}Badge`, MessageKey][] = [
  ["showUnreadBadge", "library.unreadBadge"],
  ["showDownloadedBadge", "library.downloadBadge"],
  ["showRatingBadge", "library.ratingBadge"],
  ["showLockedBadge", "library.lockedBadge"],
  ["showEpubBadge", "library.epubBadge"],
];

/** Keeps a menu open after a toggle, so several display options can be set in a row. */
const keepOpen = (e: Event) => e.preventDefault();

const RATING_STEPS = Array.from({ length: RATING_MAX - RATING_MIN + 1 }, (_, i) => RATING_MIN + i);

const statusList = (value: unknown): string[] =>
  Array.isArray(value) ? value.filter((s): s is string => (LIBRARY_STATUSES as readonly string[]).includes(s)) : [];
const ratingStep = (value: unknown): number | null =>
  typeof value === "number" && Number.isInteger(value) && value >= RATING_MIN && value <= RATING_MAX ? value : null;

function bookKey(book: Pick<SavedBook, "sourceId" | "novelUrl">): string {
  return `${book.sourceId}:${book.novelUrl}`;
}

function bookRefs(books: readonly SavedBook[]) {
  return books.map((b) => ({ sourceId: b.sourceId, novelUrl: b.novelUrl }));
}

/**
 * The user cannot give two categories one name. The library itself allows it, because sync can
 * bring a same-named category from another device; this check is for the user's own edits only.
 */
function categoryNameTaken(categories: DesktopCategory[], name: string, except?: number): boolean {
  // Locale-independent. A few characters (such as "İ") fold differently from the sidecar, which has the last word.
  const wanted = name.toLowerCase();
  return categories.some((c) => c.id !== except && c.name.toLowerCase() === wanted);
}

function readLibraryView() {
  try {
    const saved = JSON.parse(localStorage.getItem(LIBRARY_VIEW_KEY) ?? "{}");
    return {
      category: (typeof saved.activeCategory === "number" || saved.activeCategory === "NONE"
        ? saved.activeCategory
        : "ALL") as LibraryTab,
      sort: LIBRARY_SORTS.find(([key]) => key === saved.sortBy)?.[0] ?? "LAST_READ",
      sortAsc: saved.sortAsc === true,
      unreadOnly: saved.unreadOnly === true,
      downloadedOnly: saved.downloadedOnly === true,
      // Older saves kept these two as switches, and 18+ as ONLY or HIDE.
      notify: savedTriState(saved.notify, saved.notifyOnly === true ? "INCLUDE" : "ANY"),
      autoDownload: savedTriState(saved.autoDownload, saved.autoDownloadOnly === true ? "INCLUDE" : "ANY"),
      adult: savedTriState(saved.adult, saved.adultFilter === "ONLY" ? "INCLUDE" : saved.adultFilter === "HIDE" ? "EXCLUDE" : "ANY"),
      // Older saves kept one status and a minimum rating; they become an include list and a range.
      statusInclude: Array.isArray(saved.statusInclude) ? statusList(saved.statusInclude) : statusList([saved.statusFilter]),
      statusExclude: statusList(saved.statusExclude),
      typeFilter: LIBRARY_TYPES.find((value) => value === saved.typeFilter) ?? "ALL",
      sourceFilter: typeof saved.sourceFilter === "string" ? saved.sourceFilter : "ALL",
      ratingMin: ratingStep(saved.ratingMin) ?? ratingStep(saved.minRating) ?? RATING_MIN,
      ratingMax: ratingStep(saved.ratingMax) ?? RATING_MAX,
      viewMode: saved.viewMode === "LIST" ? "LIST" as const : "GRID" as const,
    };
  } catch {
    return null;
  }
}

export function LibraryView({
  state,
  coverBaseUrl,
}: {
  state: ReaderState;
  coverBaseUrl: string | null;
}) {
  const { t } = useI18n();
  const { showToast } = useToast();
  const [desktopPrefs, updateDesktopPrefs] = useDesktopPrefs();
  const scrollRef = useScrollMemory("library");
  const [query, setQuery] = useState("");
  const [savedView] = useState(readLibraryView);
  const [activeCategory, setActiveCategory] = useState<LibraryTab>(savedView?.category ?? "ALL");
  const [sortBy, setSortBy] = useState<LibrarySort>(savedView?.sort ?? "LAST_READ");
  const [sortAsc, setSortAsc] = useState(savedView?.sortAsc ?? false);
  const [unreadOnly, setUnreadOnly] = useState(savedView?.unreadOnly ?? false);
  const [downloadedOnly, setDownloadedOnly] = useState(savedView?.downloadedOnly ?? false);
  const [notify, setNotify] = useState<TriState>(savedView?.notify ?? "ANY");
  const [autoDownload, setAutoDownload] = useState<TriState>(savedView?.autoDownload ?? "ANY");
  const [adult, setAdult] = useState<TriState>(savedView?.adult ?? "ANY");
  const [statusInclude, setStatusInclude] = useState<string[]>(savedView?.statusInclude ?? []);
  const [statusExclude, setStatusExclude] = useState<string[]>(savedView?.statusExclude ?? []);
  const [typeFilter, setTypeFilter] = useState<LibraryTypeFilter>(savedView?.typeFilter ?? "ALL");
  const [sourceFilter, setSourceFilter] = useState<string>(savedView?.sourceFilter ?? "ALL");
  const [ratingMin, setRatingMin] = useState<number>(Math.min(savedView?.ratingMin ?? RATING_MIN, savedView?.ratingMax ?? RATING_MAX));
  const [ratingMax, setRatingMax] = useState<number>(savedView?.ratingMax ?? RATING_MAX);
  const [viewMode, setViewMode] = useState<"GRID" | "LIST">(savedView?.viewMode ?? "GRID");
  const [showFilters, setShowFilters] = useState(false);
  const [showCategoriesModal, setShowCategoriesModal] = useState(false);
  const [showStatsModal, setShowStatsModal] = useState(false);
  const [selectMode, setSelectMode] = useState(false);
  const [selectedBookKeys, setSelectedBookKeys] = useState<Set<string>>(() => new Set());
  const [confirmBulkRemove, setConfirmBulkRemove] = useState<SavedBook[] | null>(null);
  const [draggingImport, setDraggingImport] = useState(false);
  const preview = state.bookImportPreview;
  const [newCategoryName, setNewCategoryName] = useState("");
  // Counts create submissions, so a refused one gives its name back only if it is still the latest.
  const categorySubmission = useRef(0);
  const [editingCatId, setEditingCatId] = useState<number | null>(null);
  const [editingCatName, setEditingCatName] = useState("");
  const [shelfPinPrompt, setShelfPinPrompt] = useState<{
    catId: number;
    catName: string;
    targetHidden: boolean;
    create: boolean;
  } | null>(null);
  const [shelfPinInput, setShelfPinInput] = useState("");
  const [shelfPinConfirm, setShelfPinConfirm] = useState("");
  const [contextMenu, setContextMenu] = useState<{
    x: number;
    y: number;
    book: SavedBook;
  } | null>(null);
  const [confirmRemoveBook, setConfirmRemoveBook] = useState<SavedBook | null>(null);
  const [confirmDeleteCat, setConfirmDeleteCat] = useState<{ id: number; name: string } | null>(null);

  // Drag-and-drop EPUB/TXT import directly onto the Library window.
  useEffect(() => {
    let active = true;
    let unlisten: (() => void) | null = null;
    getCurrentWindow()
      .onDragDropEvent((event) => {
        if (!active) return;
        const payload = event.payload;
        if (payload.type === "enter" || payload.type === "over") {
          setDraggingImport(true);
        } else if (payload.type === "leave") {
          setDraggingImport(false);
        } else if (payload.type === "drop") {
          setDraggingImport(false);
          const match = payload.paths.find((p) => /\.(epub|txt)$/i.test(p));
          if (match) {
            void rpc("prepareBookImport", { path: match }).catch(() => {});
          } else if (payload.paths.length > 0) {
            showToast(translate("library.dropToImport"), "info");
          }
        }
      })
      .then((fn) => {
        if (active) unlisten = fn;
        else fn();
      })
      .catch(() => {});
    return () => {
      active = false;
      unlisten?.();
    };
  }, [showToast]);

  useEffect(() => {
    const close = () => setContextMenu(null);
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== "Escape") return;
      if (showCategoriesModal || showStatsModal || confirmRemoveBook || confirmDeleteCat || confirmBulkRemove || preview) {
        return;
      }
      // An open menu, popover or select closes itself first.
      if (document.querySelector('[role="menu"], [role="dialog"], [role="listbox"]')) return;
      if (contextMenu) {
        e.preventDefault();
        e.stopPropagation();
        setContextMenu(null);
      } else if (selectMode) {
        e.preventDefault();
        e.stopPropagation();
        setSelectMode(false);
        setSelectedBookKeys(new Set());
      }
    };
    window.addEventListener("click", close);
    window.addEventListener("keydown", onKey, true);
    return () => {
      window.removeEventListener("click", close);
      window.removeEventListener("keydown", onKey, true);
    };
  }, [
    contextMenu,
    selectMode,
    showCategoriesModal,
    showStatsModal,
    confirmRemoveBook,
    confirmDeleteCat,
    confirmBulkRemove,
    preview,
  ]);

  // Without the All tab, books on no shelf get their own tab (Android lists them under its default category).
  const hasUncategorized = state.library.some((b) => b.categoryId == null);
  const showAllTab = desktopPrefs.showAllTab || (state.categories.length === 0 && !hasUncategorized);
  const tabs = useMemo<LibraryTab[]>(() => [
    ...(showAllTab ? ["ALL" as const] : []),
    ...(!showAllTab && hasUncategorized ? ["NONE" as const] : []),
    ...state.categories.map((c) => c.id),
  ], [showAllTab, hasUncategorized, state.categories]);

  // Fall back to the first tab if the selected one was deleted or turned off.
  useEffect(() => {
    if (tabs.length > 0 && !tabs.includes(activeCategory)) setActiveCategory(tabs[0]);
  }, [activeCategory, tabs]);

  // Close the inline shelf PIN prompt once hidden shelves successfully unlock.
  useEffect(() => {
    if (shelfPinPrompt && state.hiddenShelvesUnlocked) {
      setShelfPinPrompt(null);
      setShelfPinInput("");
      setShelfPinConfirm("");
    }
  }, [shelfPinPrompt, state.hiddenShelvesUnlocked]);

  useEffect(() => {
    try {
      localStorage.setItem(LIBRARY_VIEW_KEY, JSON.stringify({
        activeCategory,
        sortBy,
        sortAsc,
        unreadOnly,
        downloadedOnly,
        notify,
        autoDownload,
        adult,
        statusInclude,
        statusExclude,
        typeFilter,
        sourceFilter,
        ratingMin,
        ratingMax,
        viewMode,
      }));
    } catch {
      // The current view remains usable with browser storage unavailable.
    }
  }, [
    activeCategory,
    sortBy,
    sortAsc,
    unreadOnly,
    downloadedOnly,
    notify,
    autoDownload,
    adult,
    statusInclude,
    statusExclude,
    typeFilter,
    sourceFilter,
    ratingMin,
    ratingMax,
    viewMode,
  ]);

  const librarySources = useMemo(() => {
    const names = new Map<string, string>();
    for (const s of state.sources) names.set(s.sourceId, s.name);
    const ids = Array.from(new Set(state.library.map((b) => b.sourceId)));
    return ids
      .map((id) => ({
        id,
        name: id === "0" ? t("library.localBooks") : names.get(id) ?? t("library.sourceNamed", { id: id.slice(0, 6) }),
      }))
      .sort((a, b) => a.name.localeCompare(b.name));
  }, [state.library, state.sources, t]);

  const activeFilterCount =
    (unreadOnly ? 1 : 0) +
    (downloadedOnly ? 1 : 0) +
    (notify !== "ANY" ? 1 : 0) +
    (autoDownload !== "ANY" ? 1 : 0) +
    (adult !== "ANY" ? 1 : 0) +
    (statusInclude.length + statusExclude.length > 0 ? 1 : 0) +
    (typeFilter !== "ALL" ? 1 : 0) +
    (sourceFilter !== "ALL" ? 1 : 0) +
    (ratingRangeActive(ratingMin, ratingMax) ? 1 : 0);

  const hiddenCategories = useMemo(() => new Set(state.categories.filter((c) => c.isHidden).map((c) => c.id)), [state.categories]);
  const adultSourceIds = useMemo(
    () => new Set(state.sources.filter((s) => s.adult).map((s) => s.sourceId)),
    [state.sources],
  );
  const epubSourceIds = useMemo(() => new Set(state.sources.filter((s) => s.epub).map((s) => s.sourceId)), [state.sources]);
  const includeHiddenInAll = desktopPrefs.includeHiddenInAll;
  const includeLocked = desktopPrefs.includeLockedInTotals;
  const tabCount = (tab: LibraryTab) =>
    state.library.filter((book) => inLibraryTab(book, tab, hiddenCategories, includeHiddenInAll)).length;
  const scopeCount = tabCount(activeCategory);
  const filtered = useMemo(
    () =>
      filterLibrary(state.library, {
        tab: activeCategory,
        hiddenCategoryIds: hiddenCategories,
        includeHiddenInAll,
        includeLockedInTotals: includeLocked,
        unreadOnly,
        downloadedOnly,
        notify,
        autoDownload,
        statusInclude,
        statusExclude,
        type: typeFilter,
        source: sourceFilter,
        ratingMin,
        ratingMax,
        adult,
        adultSourceIds,
        epubSourceIds,
        query,
        sort: sortBy,
        ascending: sortAsc,
      }),
    [
      state.library,
      activeCategory,
      hiddenCategories,
      includeHiddenInAll,
      includeLocked,
      unreadOnly,
      downloadedOnly,
      notify,
      autoDownload,
      statusInclude,
      statusExclude,
      typeFilter,
      sourceFilter,
      ratingMin,
      ratingMax,
      adult,
      adultSourceIds,
      epubSourceIds,
      query,
      sortBy,
      sortAsc,
    ],
  );

  /** EPUB follows Android's EPUB badge toggle, for imports and whole-book sources; TXT books keep their plain label. */
  const formatBadge = (book: SavedBook): "EPUB" | "TXT" | null => {
    const type = bookType(book, epubSourceIds);
    if (type === "EPUB") return desktopPrefs.showEpubBadge ? "EPUB" : null;
    return type === "TXT" ? "TXT" : null;
  };

  // Imported books whose file is only in the account's Book Locker.
  const lockerFiles = state.cloud?.email ? state.cloud.bookLocker?.files : undefined;
  const cloudOnly = (book: SavedBook) => {
    if (book.sourceId !== "0" || !lockerFiles) return false;
    const file = lockerFiles[book.novelUrl];
    return Boolean(file?.inCloud && !file.local);
  };

  const openBook = (book: SavedBook) =>
    rpc("openSaved", { sourceId: book.sourceId, novelUrl: book.novelUrl });

  const resumeBook = (book: SavedBook) =>
    rpc("resumeSaved", { sourceId: book.sourceId, novelUrl: book.novelUrl });

  const toggleBookSelected = (book: SavedBook) => {
    const key = bookKey(book);
    setSelectedBookKeys((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  };

  const resetAllFilters = () => {
    setUnreadOnly(false);
    setDownloadedOnly(false);
    setNotify("ANY");
    setAutoDownload("ANY");
    setAdult("ANY");
    setStatusInclude([]);
    setStatusExclude([]);
    setTypeFilter("ALL");
    setSourceFilter("ALL");
    setRatingMin(RATING_MIN);
    setRatingMax(RATING_MAX);
  };

  async function chooseBook() {
    const path = await open({ multiple: false, directory: false, filters: [{ name: t("library.books"), extensions: ["epub", "txt"] }] });
    if (typeof path === "string") await rpc("prepareBookImport", { path });
  }

  // Selection outlives filter changes, so act on every selected book, not only the ones still shown.
  const selectedBooks = selectMode ? state.library.filter((b) => selectedBookKeys.has(bookKey(b))) : [];
  const finishSelect = () => {
    setSelectMode(false);
    setSelectedBookKeys(new Set());
  };
  const sortLabel = LIBRARY_SORTS.find(([key]) => key === sortBy)?.[1] ?? LIBRARY_SORTS[0][1];
  const hiddenShelves = useHiddenShelves(state);

  return (
    <div className="relative flex h-full flex-col">
      {selectMode ? (
        <HeaderBar
          title={
            <div role="region" aria-label={t("library.selectionRegion")} className="flex min-w-0 items-center gap-2">
              <IconButton label={t("library.exitSelection")} onClick={finishSelect}>
                <X />
              </IconButton>
              <span className="text-body font-semibold text-accent tabular-nums" data-tauri-drag-region>
                {t("common.selectedCount", { count: selectedBooks.length })}
              </span>
              <Button variant="ghost" size="sm" onClick={() => setSelectedBookKeys(new Set(filtered.map(bookKey)))}>
                {t("library.selectVisible", { count: filtered.length })}
              </Button>
            </div>
          }
          actions={
            <>
              {state.categories.length > 0 && (
                <DropdownMenu>
                  <DropdownMenuTrigger asChild>
                    <Button variant="ghost" disabled={selectedBooks.length === 0 || state.busy}>
                      <Folder className="text-accent" />
                      {t("library.moveToShelf")}
                      <ChevronDown className="text-muted-foreground" />
                    </Button>
                  </DropdownMenuTrigger>
                  <DropdownMenuContent align="end" className="w-52">
                    <DropdownMenuItem
                      onSelect={() => {
                        const books = selectedBooks;
                        void rpc("bulkSetBookCategory", { books: bookRefs(books), categoryId: null })
                          .then(() => showToast(t("library.movedUncategorized", { count: books.length }), "success"))
                          .catch(() => {});
                        finishSelect();
                      }}
                    >
                      {t("library.noneUncategorized")}
                    </DropdownMenuItem>
                    {state.categories.map((cat) => (
                      <DropdownMenuItem
                        key={cat.id}
                        onSelect={() => {
                          const books = selectedBooks;
                          void rpc("bulkSetBookCategory", { books: bookRefs(books), categoryId: cat.id })
                            .then(() => showToast(t("library.movedTo", { count: books.length, name: cat.name }), "success"))
                            .catch(() => {});
                          finishSelect();
                        }}
                      >
                        <span className="truncate">{cat.name}</span>
                      </DropdownMenuItem>
                    ))}
                  </DropdownMenuContent>
                </DropdownMenu>
              )}
              <Button
                variant="ghost"
                disabled={selectedBooks.length === 0 || state.busy}
                onClick={() => {
                  const books = selectedBooks;
                  void rpc("bulkMarkBooksRead", { books: bookRefs(books), read: true })
                    .then(() => showToast(t("library.markedRead", { count: books.length }), "success"))
                    .catch(() => {});
                  finishSelect();
                }}
              >
                <BookCheck className="text-accent" />
                {t("library.markRead")}
              </Button>
              <Button
                variant="ghost"
                disabled={selectedBooks.length === 0 || state.busy}
                onClick={() => {
                  const books = selectedBooks;
                  void rpc("bulkMarkBooksRead", { books: bookRefs(books), read: false })
                    .then(() => showToast(t("library.markedUnread", { count: books.length }), "success"))
                    .catch(() => {});
                  finishSelect();
                }}
              >
                <BookX />
                {t("library.markUnread")}
              </Button>
              {selectedBooks.some((b) => b.sourceId !== "0") && (
                <Button
                  variant="ghost"
                  disabled={state.busy || state.offline}
                  aria-description={state.offline ? t("library.goOnlineToDownload") : t("library.queueAllChapters")}
                  onClick={() => {
                    const web = selectedBooks.filter((b) => b.sourceId !== "0");
                    void rpc("bulkDownloadBooks", { books: bookRefs(web) })
                      .then(() => showToast(t("library.queuedDownloads", { count: web.length }), "success"))
                      .catch(() => {});
                    finishSelect();
                  }}
                >
                  <Download className="text-accent" />
                  {t("common.download")}
                </Button>
              )}
              <Button
                variant="ghost"
                className="text-destructive hover:bg-destructive-soft hover:text-destructive"
                disabled={selectedBooks.length === 0 || state.busy}
                onClick={() => setConfirmBulkRemove(selectedBooks)}
              >
                <Trash2 />
                {t("common.remove")}
              </Button>
            </>
          }
        />
      ) : (
        <HeaderBar
          title={
            <div className="flex items-baseline gap-2" data-tauri-drag-region>
              <h1 className="text-title font-semibold tracking-[-0.015em]" data-tauri-drag-region>
                {t("library.title")}
              </h1>
              {scopeCount > 0 && (
                <span className="text-meta text-faint tabular-nums" data-tauri-drag-region>
                  {filtered.length}
                  {filtered.length !== scopeCount ? ` / ${scopeCount}` : ""}
                </span>
              )}
            </div>
          }
          search={
            state.library.length > 0 && (
              <SearchPill
                value={query}
                onChange={setQuery}
                placeholder={t("library.searchPlaceholder")}
                className="w-[220px]"
                tourTarget="library-search"
              />
            )
          }
          actions={
            state.library.length > 0 && (
              <>
                {/* The tour's "Filter & sort" step covers both controls. */}
                <span data-tour="library-filter" className="inline-flex items-center gap-1.5">
                <DropdownMenu>
                  <DropdownMenuTrigger asChild>
                    <SortTrigger
                      label={t(sortLabel)}
                      ascending={sortAsc}
                      aria-label={`${t("library.sortBy")}: ${t(sortLabel)}, ${t(sortAsc ? "library.ascending" : "library.descending")}`}
                    />
                  </DropdownMenuTrigger>
                  <DropdownMenuContent align="end" className="w-52">
                    <DropdownMenuLabel>{t("library.sortBy")}</DropdownMenuLabel>
                    <DropdownMenuRadioGroup value={sortBy} onValueChange={(v) => setSortBy(v as LibrarySort)}>
                      {LIBRARY_SORTS.map(([key, label]) => (
                        <DropdownMenuRadioItem key={key} value={key}>
                          {t(label)}
                        </DropdownMenuRadioItem>
                      ))}
                    </DropdownMenuRadioGroup>
                    <DropdownMenuSeparator />
                    <DropdownMenuRadioGroup value={sortAsc ? "ASC" : "DESC"} onValueChange={(v) => setSortAsc(v === "ASC")}>
                      <DropdownMenuRadioItem value="ASC">{t("library.ascending")}</DropdownMenuRadioItem>
                      <DropdownMenuRadioItem value="DESC">{t("library.descending")}</DropdownMenuRadioItem>
                    </DropdownMenuRadioGroup>
                  </DropdownMenuContent>
                </DropdownMenu>

                <Popover open={showFilters} onOpenChange={setShowFilters}>
                  <PopoverTrigger asChild>
                    <Button
                      variant="control"
                      className={activeFilterCount > 0 ? "text-accent hover:text-accent" : undefined}
                    >
                      <SlidersHorizontal />
                      {t("library.filters")}
                      {activeFilterCount > 0 && <Badge variant="accent">{activeFilterCount}</Badge>}
                    </Button>
                  </PopoverTrigger>
                  <PopoverContent align="end" className="w-[340px] p-0">
                    <div className="flex items-center justify-between border-b border-border px-4 py-2.5">
                      <span className="text-body font-semibold">{t("library.filters")}</span>
                      <Button variant="ghost" size="sm" disabled={activeFilterCount === 0} onClick={resetAllFilters}>
                        <RotateCcw />
                        {t("library.resetFilters")}
                      </Button>
                    </div>
                    <div className="flex flex-col gap-4 p-4">
                      <div className="flex flex-wrap gap-1.5">
                        <FilterChip label={t("library.filterUnread")} active={unreadOnly} onClick={() => setUnreadOnly((v) => !v)} />
                        <FilterChip label={t("library.filterDownloaded")} active={downloadedOnly} onClick={() => setDownloadedOnly((v) => !v)} />
                      </div>

                      <ToggleGroup
                        type="single"
                        size="sm"
                        value={typeFilter}
                        onValueChange={(v) => v && setTypeFilter(v as LibraryTypeFilter)}
                        className="w-full"
                      >
                        {LIBRARY_TYPES.map((type) => (
                          <ToggleGroupItem key={type} value={type} className="flex-1">
                            {t(TYPE_LABELS[type])}
                          </ToggleGroupItem>
                        ))}
                      </ToggleGroup>

                      <FilterSection title={t("library.alertsContent")} hint={t("library.statusHint")}>
                        <div className="flex flex-wrap gap-1.5">
                          <TriStateChip label={t("library.filterNotifications")} state={notify} onClick={() => setNotify(nextTriState)} />
                          <TriStateChip label={t("library.filterAutoDownload")} state={autoDownload} onClick={() => setAutoDownload(nextTriState)} />
                          <TriStateChip label={t("library.filterAdult")} state={adult} onClick={() => setAdult(nextTriState)} />
                        </div>
                      </FilterSection>

                      <FilterSection
                        title={t("library.yourRating")}
                        hint={ratingRangeActive(ratingMin, ratingMax) ? t("library.unratedHidden") : t("library.anyRating")}
                      >
                        <div className="flex items-center gap-2 text-meta text-muted-foreground">
                          <RatingSelect
                            label={t("library.lowestRating")}
                            value={ratingMin}
                            onChange={(value) => {
                              setRatingMin(value);
                              if (value > ratingMax) setRatingMax(value);
                            }}
                          />
                          <span aria-hidden>{t("library.ratingTo")}</span>
                          <RatingSelect
                            label={t("library.highestRating")}
                            value={ratingMax}
                            onChange={(value) => {
                              setRatingMax(value);
                              if (value < ratingMin) setRatingMin(value);
                            }}
                          />
                        </div>
                      </FilterSection>

                      <FilterSection title={t("library.status")} hint={t("library.statusHint")}>
                        <div className="flex flex-wrap gap-1.5">
                          {LIBRARY_STATUSES.map((st) => (
                            <TriStateChip
                              key={st}
                              label={t(STATUS_LABELS[st])}
                              state={statusState(st, statusInclude, statusExclude)}
                              onClick={() => {
                                const next = cycleStatus(st, statusInclude, statusExclude);
                                setStatusInclude(next.include);
                                setStatusExclude(next.exclude);
                              }}
                            />
                          ))}
                        </div>
                      </FilterSection>

                      {librarySources.length > 1 && (
                        <FilterSection title={t("library.source")}>
                          <OptionSelect
                            label={t("library.source")}
                            value={sourceFilter}
                            onChange={setSourceFilter}
                            className="w-full max-w-none"
                            options={[
                              { value: "ALL", label: t("library.allSources") },
                              ...librarySources.map((src) => ({ value: src.id, label: src.name })),
                            ]}
                          />
                        </FilterSection>
                      )}
                    </div>
                  </PopoverContent>
                </Popover>
                </span>

                <ToggleGroup
                  type="single"
                  value={viewMode}
                  onValueChange={(v) => v && setViewMode(v as "GRID" | "LIST")}
                  aria-label={t("library.viewMode")}
                >
                  <ToggleGroupItem value="GRID" aria-label={t("library.switchToGrid")} className="px-2">
                    <LayoutGrid />
                  </ToggleGroupItem>
                  <ToggleGroupItem value="LIST" aria-label={t("library.switchToList")} className="px-2">
                    <List />
                  </ToggleGroupItem>
                </ToggleGroup>

                <span data-tour="library-update" className="inline-flex">
                  <LibraryUpdateButton
                    state={state}
                    categoryId={activeCategory === "ALL" ? null : activeCategory === "NONE" ? UNCATEGORIZED_ID : activeCategory}
                    label={
                      activeCategory === "ALL"
                        ? t("common.update")
                        : activeCategory === "NONE"
                          ? t("library.updateUncategorized")
                          : t("library.updateCategory")
                    }
                  />
                </span>
              </>
            )
          }
          overflow={
            <DropdownMenu>
              {/* The library tour points its Select and Import steps at this menu. */}
              <span data-tour="library-select" className="inline-flex">
                <DropdownMenuTrigger asChild>
                  <Button variant="ghost" size="icon" aria-label={t("library.moreActions")} data-tour="library-import">
                    <MoreHorizontal className="size-4" />
                  </Button>
                </DropdownMenuTrigger>
              </span>
              <DropdownMenuContent align="end" className="w-60">
                <DropdownMenuItem disabled={state.busy} onSelect={() => void chooseBook()}>
                  <FileUp />
                  {t("library.import")}
                </DropdownMenuItem>
                {state.library.length > 0 && (
                  <>
                    <DropdownMenuItem onSelect={() => setSelectMode(true)}>
                      <CheckSquare />
                      {t("library.selectMultiple")}
                    </DropdownMenuItem>
                    <DropdownMenuItem onSelect={() => setShowStatsModal(true)}>
                      <BarChart3 />
                      {t("library.statistics")}
                    </DropdownMenuItem>
                  </>
                )}
                {hiddenShelves.available && (
                  <DropdownMenuItem disabled={state.busy} onSelect={hiddenShelves.toggle}>
                    <hiddenShelves.Icon />
                    {hiddenShelves.label}
                  </DropdownMenuItem>
                )}
                {state.library.length > 0 && (
                  <>
                    <DropdownMenuSeparator />
                    <DropdownMenuSub>
                      <DropdownMenuSubTrigger>
                        <Eye />
                        {t("library.displayBadges")}
                      </DropdownMenuSubTrigger>
                      <DropdownMenuSubContent className="w-72">
                        <DropdownMenuRadioGroup
                          value={desktopPrefs.cardSize}
                          onValueChange={(cardSize) => updateDesktopPrefs({ cardSize: cardSize as CardSizePreset })}
                        >
                          {(Object.keys(CARD_SIZE_MIN_PX) as CardSizePreset[]).map((size) => (
                            <DropdownMenuRadioItem key={size} value={size} onSelect={keepOpen}>
                              {t(CARD_SIZE_MIN_PX[size].label)}
                            </DropdownMenuRadioItem>
                          ))}
                        </DropdownMenuRadioGroup>
                        <DropdownMenuSeparator />
                        {BADGE_PREFS.map(([pref, label]) => (
                          <DropdownMenuCheckboxItem
                            key={pref}
                            checked={desktopPrefs[pref]}
                            onSelect={keepOpen}
                            onCheckedChange={(on) => updateDesktopPrefs({ [pref]: on === true })}
                          >
                            {t(label)}
                          </DropdownMenuCheckboxItem>
                        ))}
                        <DropdownMenuSeparator />
                        <DropdownMenuLabel>{t("library.tabsTotals")}</DropdownMenuLabel>
                        <DropdownMenuCheckboxItem
                          checked={desktopPrefs.showAllTab}
                          onSelect={keepOpen}
                          onCheckedChange={(on) => updateDesktopPrefs({ showAllTab: on === true })}
                        >
                          {t("library.allTab")}
                        </DropdownMenuCheckboxItem>
                        {state.hiddenShelvesUnlocked && hiddenCategories.size > 0 && (
                          <DropdownMenuCheckboxItem
                            checked={desktopPrefs.includeHiddenInAll}
                            onSelect={keepOpen}
                            onCheckedChange={(on) => updateDesktopPrefs({ includeHiddenInAll: on === true })}
                          >
                            {t("library.hiddenInAll")}
                          </DropdownMenuCheckboxItem>
                        )}
                        <DropdownMenuCheckboxItem
                          checked={desktopPrefs.includeLockedInTotals}
                          onSelect={keepOpen}
                          onCheckedChange={(on) => updateDesktopPrefs({ includeLockedInTotals: on === true })}
                        >
                          {t("library.lockedInTotals")}
                        </DropdownMenuCheckboxItem>
                      </DropdownMenuSubContent>
                    </DropdownMenuSub>
                  </>
                )}
              </DropdownMenuContent>
            </DropdownMenu>
          }
        />
      )}
      {hiddenShelves.dialog}

      {/* Category tabs strip */}
      {state.library.length > 0 && (
        <div className="flex items-center gap-1.5 overflow-x-auto border-b border-[var(--border-hairline)] px-6 py-2">
          {tabs.map((tab) => (
            <CategoryTab
              key={tab}
              label={
                tab === "ALL"
                  ? t("library.all")
                  : tab === "NONE"
                    ? t("library.uncategorized")
                    : (state.categories.find((c) => c.id === tab)?.name ?? "")
              }
              count={tabCount(tab)}
              active={activeCategory === tab}
              onClick={() => setActiveCategory(tab)}
            />
          ))}
          <button
            type="button"
            onClick={() => setShowCategoriesModal(true)}
            title={t("library.manageCategories")}
            data-tour="library-categories"
            className="ms-auto inline-flex h-7 shrink-0 items-center gap-1 rounded-full border border-[var(--border-hairline)] px-2.5 text-[11.5px] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
          >
            <FolderPlus className="h-3 w-3" />
            {t("library.categories")}
          </button>
        </div>
      )}

      {preview && (
        <ConfirmDialog title={t("library.importBook")}
          message={`${preview.title}${preview.author ? ` ${t("library.byAuthor", { author: preview.author })}` : ""} · ${t("common.chapterCount", { count: preview.chapterCount })}`}
          confirmLabel={t("library.addToLibrary")} tone="accent"
          onCancel={() => void rpc("cancelBookImport")}
          onConfirm={() => void rpc("confirmBookImport")} />
      )}

      {/* Main Content */}
      <div
        ref={scrollRef}
        className="flex-1 overflow-y-auto px-6 py-5 animate-view-enter"
      >
        {state.library.length === 0 ? (
          <EmptyState
            icon={Library}
            title={t("library.emptyTitle")}
            subtitle={t("library.emptyHint")}
            actionLabel={t("library.browseSources")}
            onAction={() => rpc("showBrowse")}
          />
        ) : filtered.length === 0 ? (
          <EmptyState
            icon={SearchX}
            title={t("library.noMatches")}
            subtitle={t("library.noMatchesHint")}
            actionLabel={t("library.resetView")}
            onAction={() => {
              setQuery("");
              setActiveCategory("ALL");
              resetAllFilters();
            }}
          />
        ) : viewMode === "GRID" ? (
          <div
            className="grid gap-x-4 gap-y-6"
            style={{
              gridTemplateColumns: `repeat(auto-fill, minmax(${CARD_SIZE_MIN_PX[desktopPrefs.cardSize].px}px, 1fr))`,
            }}
          >
            {filtered.map((book) => {
              const key = bookKey(book);
              const isSelected = selectMode && selectedBookKeys.has(key);
              return (
                <CoverCard
                  key={key}
                  title={book.novel.title}
                  imageUrl={coverUrl(coverBaseUrl, book.novel.thumbnailUrl)}
                  unreadCount={desktopPrefs.showUnreadBadge ? unreadOf(book, includeLocked) : undefined}
                  downloadedCount={desktopPrefs.showDownloadedBadge ? book.downloadedCount : 0}
                  lockedCount={book.lockedCount}
                  showLockedBadge={desktopPrefs.showLockedBadge}
                  includeLockedInTotals={includeLocked}
                  totalChapters={book.totalChapters}
                  readCount={book.readCount}
                  userRating={desktopPrefs.showRatingBadge ? book.userRating : null}
                  format={formatBadge(book)}
                  cloudOnly={cloudOnly(book)}
                  selectable={selectMode}
                  selected={isSelected}
                  onClick={() => (selectMode ? toggleBookSelected(book) : openBook(book))}
                  onQuickPlay={book.totalChapters > book.lockedCount ? () => void resumeBook(book) : undefined}
                  onContextMenu={(e) => {
                    e.preventDefault();
                    setContextMenu({ x: e.clientX, y: e.clientY, book });
                  }}
                />
              );
            })}
          </div>
        ) : (
          <div className="mx-auto max-w-[900px] divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/45">
            {filtered.map((book) => {
              const key = bookKey(book);
              const isSelected = selectMode && selectedBookKeys.has(key);
              const img = coverUrl(coverBaseUrl, book.novel.thumbnailUrl);
              const total = totalOf(book, includeLocked);
              const unread = unreadOf(book, includeLocked);
              const format = formatBadge(book);
              const pct = total > 0 ? Math.min(100, Math.round((book.readCount / total) * 100)) : 0;
              return (
                <div
                  key={key}
                  onContextMenu={(e) => {
                    e.preventDefault();
                    setContextMenu({ x: e.clientX, y: e.clientY, book });
                  }}
                  className={`flex items-center gap-3.5 px-3.5 py-2.5 transition-colors ${
                    isSelected ? "bg-[var(--accent-soft)]/60" : "hover:bg-[var(--row-hover)]"
                  }`}
                >
                  {selectMode && (
                    <button
                      type="button"
                      aria-label={
                        isSelected
                          ? t("library.deselectNamed", { title: book.novel.title })
                          : t("library.selectNamed", { title: book.novel.title })
                      }
                      onClick={() => toggleBookSelected(book)}
                      className="flex h-6 w-6 shrink-0 items-center justify-center text-[var(--accent)]"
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
                    onClick={() => (selectMode ? toggleBookSelected(book) : openBook(book))}
                    className="flex min-w-0 flex-1 items-center gap-3.5 text-start"
                  >
                    <div className="h-14 w-10 shrink-0 overflow-hidden rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)]">
                      <CoverImage src={img} alt="" iconClassName="h-4 w-4 opacity-40" />
                    </div>
                    <div className="min-w-0 flex-1">
                      <div className="truncate text-[13.5px] font-medium text-[var(--text-primary)]">
                        {book.novel.title}
                      </div>
                      <div className="mt-0.5 flex items-center gap-2 text-[12px] text-[var(--text-secondary)]">
                        {book.novel.author && <span className="truncate">{book.novel.author}</span>}
                        <span className="tabular-nums text-[var(--text-muted)]">
                          {t("library.readProgress", { read: book.readCount, total, percent: pct })}
                        </span>
                      </div>
                    </div>
                  </button>

                  <div className="flex shrink-0 items-center gap-2">
                    {format && (
                      <span className="rounded-md bg-[var(--bg-elevated)] px-1.5 py-0.5 text-[10px] font-semibold uppercase tracking-wide text-[var(--text-secondary)]">
                        {format}
                      </span>
                    )}
                    {cloudOnly(book) && (
                      <span className="inline-flex items-center gap-1 rounded-md bg-[var(--bg-elevated)] px-1.5 py-0.5 text-[10px] font-medium text-[var(--text-secondary)]">
                        <Cloud className="h-3 w-3" />
                        {t("bookLocker.badge")}
                      </span>
                    )}
                    {desktopPrefs.showRatingBadge && book.userRating != null && (
                      <span className="inline-flex items-center gap-0.5 rounded-md bg-[var(--premium-gold-soft)] px-1.5 py-0.5 text-[11px] font-medium text-[var(--premium-gold)] tabular-nums">
                        <Star className="h-3 w-3 fill-current" />
                        {book.userRating}
                      </span>
                    )}
                    {desktopPrefs.showLockedBadge && book.lockedCount > 0 && (
                      <span className="inline-flex items-center gap-0.5 rounded-md bg-[var(--premium-gold-soft)] px-1.5 py-0.5 text-[11px] font-medium text-[var(--premium-gold)] tabular-nums">
                        <Lock className="h-3 w-3" />
                        {book.lockedCount}
                      </span>
                    )}
                    {desktopPrefs.showDownloadedBadge && book.downloadedCount > 0 && (
                      <span className="inline-flex items-center gap-1 rounded-md bg-[var(--bg-elevated)] px-1.5 py-0.5 text-[11px] text-[var(--text-secondary)] tabular-nums">
                        <Download className="h-3 w-3 text-[var(--accent)]" />
                        {book.downloadedCount}
                      </span>
                    )}
                    {desktopPrefs.showUnreadBadge && unread > 0 && (
                      <span className="rounded-md bg-[var(--accent)] px-2 py-0.5 text-[11px] font-semibold text-[var(--accent-fg)] tabular-nums">
                        {unread}
                      </span>
                    )}
                  </div>
                </div>
              );
            })}
          </div>
        )}
      </div>

      {/* Right-click context menu */}
      {contextMenu && (
        <div
          style={{ left: Math.min(contextMenu.x, window.innerWidth - 220), top: Math.min(contextMenu.y, window.innerHeight - 240) }}
          onClick={(e) => e.stopPropagation()}
          className="fixed z-50 w-[210px] rounded-xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] p-1.5 text-[12.5px] shadow-2xl"
        >
          <button
            type="button"
            onClick={() => {
              const b = contextMenu.book;
              setContextMenu(null);
              void resumeBook(b);
            }}
            className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-start hover:bg-[var(--row-hover)]"
          >
            <Play className="h-3.5 w-3.5 text-[var(--accent)]" />
            {t("library.resumeReading")}
          </button>
          <button
            type="button"
            onClick={() => {
              const b = contextMenu.book;
              setContextMenu(null);
              openBook(b);
            }}
            className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-start hover:bg-[var(--row-hover)]"
          >
            <Folder className="h-3.5 w-3.5 text-[var(--text-secondary)]" />
            {t("library.openDetails")}
          </button>

          {state.categories.length > 0 && (
            <div className="my-1 border-t border-[var(--border-hairline)] pt-1">
              <div className="px-2.5 py-1 text-[10.5px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
                {t("library.category")}
              </div>
              <button
                type="button"
                onClick={() => {
                  const b = contextMenu.book;
                  setContextMenu(null);
                  rpc("setBookCategory", { sourceId: b.sourceId, novelUrl: b.novelUrl, categoryId: null });
                }}
                className={`flex w-full items-center justify-between rounded-lg px-2.5 py-1 text-start hover:bg-[var(--row-hover)] ${
                  contextMenu.book.categoryId == null ? "text-[var(--accent)] font-medium" : ""
                }`}
              >
                {t("common.none")}
              </button>
              {state.categories.map((c) => (
                <button
                  key={c.id}
                  type="button"
                  onClick={() => {
                    const b = contextMenu.book;
                    setContextMenu(null);
                    rpc("setBookCategory", { sourceId: b.sourceId, novelUrl: b.novelUrl, categoryId: c.id });
                  }}
                  className={`flex w-full items-center justify-between rounded-lg px-2.5 py-1 text-start hover:bg-[var(--row-hover)] ${
                    contextMenu.book.categoryId === c.id ? "text-[var(--accent)] font-medium" : ""
                  }`}
                >
                  <span className="truncate">{c.name}</span>
                </button>
              ))}
            </div>
          )}

          <div className="mt-1 border-t border-[var(--border-hairline)] pt-1">
            <button
              type="button"
              onClick={() => {
                const b = contextMenu.book;
                setContextMenu(null);
                setConfirmRemoveBook(b);
              }}
              className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-start text-[var(--danger)] hover:bg-[var(--danger-soft)]"
            >
              <Trash2 className="h-3.5 w-3.5" />
              {t("library.removeFromLibrary")}
            </button>
          </div>
        </div>
      )}

      {/* Manage Categories modal */}
      {showCategoriesModal && (
        <ModalDialog
          title={t("library.manageCategories")}
          onClose={() => {
            setShowCategoriesModal(false);
            setShelfPinPrompt(null);
            setShelfPinInput("");
            setShelfPinConfirm("");
          }}
          widthClass="w-[420px] max-w-[calc(100vw-32px)]"
        >
          <div className="flex flex-col gap-4">
            {shelfPinPrompt && (
              <form
                onSubmit={(e) => {
                  e.preventDefault();
                  const pin = shelfPinInput.trim();
                  if (!(shelfPinPrompt.create ? NEW_PIN : ANY_PIN).test(pin)) {
                    showToast(t("library.pinDigits"), "info");
                    return;
                  }
                  if (shelfPinPrompt.create && pin !== shelfPinConfirm.trim()) {
                    showToast(t("library.pinMismatch"), "error");
                    return;
                  }
                  const target = shelfPinPrompt;
                  void rpc("unlockHiddenShelves", {
                    pin,
                    create: target.create,
                    categoryId: target.catId,
                    categoryHidden: target.targetHidden,
                  }).catch(() => {});
                }}
                className="rounded-xl border border-[var(--accent)]/40 bg-[var(--accent-soft)]/50 p-3"
              >
                <div className="text-[12.5px] font-semibold text-[var(--text-primary)]">
                  {shelfPinPrompt.create
                    ? t("library.setPinToHide", { name: shelfPinPrompt.catName })
                    : shelfPinPrompt.targetHidden
                      ? t("library.enterPinToHide", { name: shelfPinPrompt.catName })
                      : t("library.enterPinToUnhide", { name: shelfPinPrompt.catName })}
                </div>
                <p className="mt-0.5 text-[11.5px] text-[var(--text-secondary)]">
                  {shelfPinPrompt.create
                    ? t("library.pinCreateHint")
                    : t("library.pinUnlockHint")}
                </p>
                <div className="mt-2.5 flex flex-col gap-2">
                  <input
                    type="password"
                    inputMode="numeric"
                    autoFocus
                    aria-label={t("library.pinAria")}
                    value={shelfPinInput}
                    onChange={(e) => setShelfPinInput(e.target.value.replace(/\D/g, "").slice(0, shelfPinPrompt.create ? 8 : 12))}
                    placeholder={shelfPinPrompt.create ? t("library.pinPlaceholder") : t("hidden.pin")}
                    className="h-8 w-full rounded-lg border border-[var(--border-strong)] bg-[var(--bg-canvas)] px-2.5 text-[12.5px] tracking-widest focus:border-[var(--accent)] focus:outline-none"
                  />
                  {shelfPinPrompt.create && (
                    <input
                      type="password"
                      inputMode="numeric"
                      aria-label={t("library.confirmPinAria")}
                      value={shelfPinConfirm}
                      onChange={(e) => setShelfPinConfirm(e.target.value.replace(/\D/g, "").slice(0, 8))}
                      placeholder={t("library.confirmPin")}
                      className="h-8 w-full rounded-lg border border-[var(--border-strong)] bg-[var(--bg-canvas)] px-2.5 text-[12.5px] tracking-widest focus:border-[var(--accent)] focus:outline-none"
                    />
                  )}
                  <div className="flex items-center justify-end gap-2">
                    <button
                      type="button"
                      onClick={() => {
                        setShelfPinPrompt(null);
                        setShelfPinInput("");
                        setShelfPinConfirm("");
                      }}
                      className="h-8 rounded-full border border-[var(--border-strong)] px-3 text-[11.5px] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                    >
                      {t("common.cancel")}
                    </button>
                    <button
                      type="submit"
                      disabled={
                        state.busy ||
                        shelfPinInput.length < 4 ||
                        (shelfPinPrompt.create && shelfPinConfirm.length < 4)
                      }
                      className="h-8 rounded-full bg-[var(--accent)] px-3.5 text-[11.5px] font-medium text-[var(--accent-fg)] disabled:opacity-40"
                    >
                      {shelfPinPrompt.create ? t("library.setPinHide") : t("library.unlock")}
                    </button>
                  </div>
                </div>
              </form>
            )}
            <form
              onSubmit={(e) => {
                e.preventDefault();
                const name = newCategoryName.trim();
                if (!name) return;
                if (categoryNameTaken(state.categories, name)) {
                  showToast(t("library.categoryExists", { name }), "error");
                  return;
                }
                setNewCategoryName("");
                const submission = ++categorySubmission.current;
                void rpc("createCategory", { name })
                  .then(() => showToast(t("library.categoryCreated", { name }), "success"))
                  // The sidecar has the last word on duplicates (hidden shelves included): it refuses the call,
                  // the error is shown, and the name is kept to edit.
                  .catch(() => {
                    if (submission === categorySubmission.current) setNewCategoryName((current) => current || name);
                  });
              }}
              className="flex gap-2"
            >
              <input
                type="text"
                value={newCategoryName}
                onChange={(e) => setNewCategoryName(e.target.value)}
                placeholder={t("library.newCategory")}
                className="h-9 flex-1 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-canvas)] px-3 text-[13px] focus:border-[var(--accent)] focus:outline-none"
              />
              <button
                type="submit"
                disabled={!newCategoryName.trim()}
                className="h-9 rounded-full bg-[var(--accent)] px-4 text-[12.5px] font-medium text-[var(--accent-fg)] disabled:opacity-40"
              >
                {t("library.add")}
              </button>
            </form>

            {state.categories.length === 0 ? (
              <p className="py-3 text-center text-[12.5px] text-[var(--text-secondary)]">
                {t("library.noCategories")}
              </p>
            ) : (
              <div className="divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/50">
                {state.categories.map((cat, idx) => {
                  const moveCat = (delta: number) => {
                    const nextIdx = idx + delta;
                    if (nextIdx < 0 || nextIdx >= state.categories.length) return;
                    const ids = state.categories.map((c) => c.id);
                    const [moved] = ids.splice(idx, 1);
                    ids.splice(nextIdx, 0, moved);
                    void rpc("reorderCategories", { ids }).catch(() => {});
                  };
                  return (
                    <div key={cat.id} className="flex items-center gap-1.5 px-3 py-2.5">
                      {editingCatId === cat.id ? (
                        <form
                          className="flex flex-1 gap-2"
                          onSubmit={(e) => {
                            e.preventDefault();
                            const n = editingCatName.trim();
                            if (n && categoryNameTaken(state.categories, n, cat.id)) {
                              showToast(t("library.categoryExists", { name: n }), "error");
                              return;
                            }
                            if (n) void rpc("renameCategory", { id: cat.id, name: n }).catch(() => {});
                            setEditingCatId(null);
                          }}
                        >
                          <input
                            autoFocus
                            value={editingCatName}
                            onChange={(e) => setEditingCatName(e.target.value)}
                            className="h-7 flex-1 rounded border border-[var(--accent)] bg-[var(--bg-canvas)] px-2 text-[12.5px] focus:outline-none"
                          />
                          <button type="submit" className="text-[12px] font-medium text-[var(--accent)]">
                            {t("common.save")}
                          </button>
                        </form>
                      ) : (
                        <>
                          <div className="flex flex-col">
                            <button
                              type="button"
                              disabled={idx === 0}
                              aria-label={t("library.moveUpNamed", { name: cat.name })}
                              title={t("library.moveUp")}
                              onClick={() => moveCat(-1)}
                              className="flex h-4 w-5 items-center justify-center rounded text-[var(--text-muted)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-25"
                            >
                              <ArrowUp className="h-3 w-3" />
                            </button>
                            <button
                              type="button"
                              disabled={idx === state.categories.length - 1}
                              aria-label={t("library.moveDownNamed", { name: cat.name })}
                              title={t("library.moveDown")}
                              onClick={() => moveCat(1)}
                              className="flex h-4 w-5 items-center justify-center rounded text-[var(--text-muted)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-25"
                            >
                              <ArrowDown className="h-3 w-3" />
                            </button>
                          </div>
                          <div className="min-w-0 flex-1">
                            <div className="flex items-center gap-1.5">
                              <span className="truncate text-[13px] font-medium">{cat.name}</span>
                              {cat.isDefault && (
                                <span className="rounded bg-[var(--accent-soft)] px-1.5 py-0.2 text-[10px] font-medium text-[var(--accent)]">
                                  {t("library.default")}
                                </span>
                              )}
                              {cat.isHidden && (
                                <span className="rounded bg-[var(--warn-soft)] px-1.5 py-0.2 text-[10px] font-medium text-[var(--warn)]">
                                  {t("library.hidden")}
                                </span>
                              )}
                            </div>
                          </div>
                          {!cat.isHidden && (
                            <button
                              type="button"
                              title={cat.isDefault ? t("library.clearDefaultShelf") : t("library.setDefaultShelf")}
                              aria-label={
                                cat.isDefault
                                  ? t("library.clearDefaultNamed", { name: cat.name })
                                  : t("library.setDefaultNamed", { name: cat.name })
                              }
                              onClick={() =>
                                void rpc("setDefaultCategory", { id: cat.isDefault ? null : cat.id }).catch(() => {})
                              }
                              className={`flex h-7 w-7 items-center justify-center rounded-full transition-colors hover:bg-[var(--row-hover)] ${
                                cat.isDefault ? "text-[var(--accent)]" : "text-[var(--text-muted)] hover:text-[var(--text-primary)]"
                              }`}
                            >
                              <Star className={`h-3.5 w-3.5 ${cat.isDefault ? "fill-current" : ""}`} />
                            </button>
                          )}
                          <button
                            type="button"
                            title={
                              !state.hiddenShelfPinConfigured
                                ? t("library.setPinFirst")
                                : !state.hiddenShelvesUnlocked
                                  ? t("library.unlockToChange")
                                  : cat.isHidden
                                    ? t("library.makeVisible")
                                    : t("library.hideBehindPin")
                            }
                            aria-label={cat.isHidden ? t("library.unhideNamed", { name: cat.name }) : t("library.hideNamed", { name: cat.name })}
                            onClick={() => {
                              if (!state.hiddenShelfPinConfigured || !state.hiddenShelvesUnlocked) {
                                setShelfPinInput("");
                                setShelfPinConfirm("");
                                setShelfPinPrompt({
                                  catId: cat.id,
                                  catName: cat.name,
                                  targetHidden: !cat.isHidden,
                                  create: !state.hiddenShelfPinConfigured,
                                });
                                return;
                              }
                              void rpc("setCategoryHidden", { id: cat.id, hidden: !cat.isHidden }).catch(() => {});
                            }}
                            className={`flex h-7 w-7 items-center justify-center rounded-full transition-colors hover:bg-[var(--row-hover)] ${
                              cat.isHidden ? "text-[var(--warn)]" : "text-[var(--text-muted)] hover:text-[var(--text-primary)]"
                            }`}
                          >
                            {cat.isHidden ? <EyeOff className="h-3.5 w-3.5" /> : <Lock className="h-3.5 w-3.5" />}
                          </button>
                          <button
                            type="button"
                            aria-label={t("library.renameNamed", { name: cat.name })}
                            onClick={() => {
                              setEditingCatId(cat.id);
                              setEditingCatName(cat.name);
                            }}
                            className="flex h-7 w-7 items-center justify-center rounded-full text-[var(--text-muted)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
                          >
                            <Pencil className="h-3.5 w-3.5" />
                          </button>
                          <button
                            type="button"
                            aria-label={t("library.deleteNamed", { name: cat.name })}
                            onClick={() => setConfirmDeleteCat({ id: cat.id, name: cat.name })}
                            className="flex h-7 w-7 items-center justify-center rounded-full text-[var(--text-muted)] hover:bg-[var(--danger-soft)] hover:text-[var(--danger)]"
                          >
                            <Trash2 className="h-3.5 w-3.5" />
                          </button>
                        </>
                      )}
                    </div>
                  );
                })}
              </div>
            )}
          </div>
        </ModalDialog>
      )}

      {confirmRemoveBook && (
        <ConfirmDialog
          title={t("library.removeTitle")}
          message={t("library.removeMessage", { title: confirmRemoveBook.novel.title })}
          confirmLabel={t("common.remove")}
          onCancel={() => setConfirmRemoveBook(null)}
          onConfirm={() => {
            const target = confirmRemoveBook;
            setConfirmRemoveBook(null);
            void rpc("removeFromLibrary", { sourceId: target.sourceId, novelUrl: target.novelUrl })
              .then(() => showToast(t("library.removed", { title: target.novel.title }), "info"))
              .catch(() => {});
          }}
        />
      )}

      {confirmDeleteCat && (
        <ConfirmDialog
          title={t("library.deleteCategoryTitle", { name: confirmDeleteCat.name })}
          message={t("library.deleteCategoryMessage")}
          confirmLabel={t("common.delete")}
          onCancel={() => setConfirmDeleteCat(null)}
          onConfirm={() => {
            const target = confirmDeleteCat;
            setConfirmDeleteCat(null);
            void rpc("deleteCategory", { id: target.id }).catch(() => {});
          }}
        />
      )}

      {confirmBulkRemove && (
        <ConfirmDialog
          title={t("library.bulkRemoveTitle", { count: confirmBulkRemove.length })}
          message={t("library.bulkRemoveMessage")}
          confirmLabel={t("common.remove")}
          onCancel={() => setConfirmBulkRemove(null)}
          onConfirm={() => {
            const targets = confirmBulkRemove;
            setConfirmBulkRemove(null);
            setSelectMode(false);
            setSelectedBookKeys(new Set());
            void rpc("bulkRemoveFromLibrary", {
              books: targets.map((b) => ({ sourceId: b.sourceId, novelUrl: b.novelUrl })),
            })
              .then(() => showToast(t("library.removedBooks", { count: targets.length }), "info"))
              .catch(() => {});
          }}
        />
      )}

      {showStatsModal && (
        <LibraryStatsModal
          state={state}
          includeLockedInTotals={desktopPrefs.includeLockedInTotals}
          onClose={() => setShowStatsModal(false)}
        />
      )}

      {/* Drag-and-drop EPUB / TXT import overlay */}
      {draggingImport && (
        <div className="pointer-events-none fixed inset-4 z-50 flex flex-col items-center justify-center rounded-2xl border-2 border-dashed border-[var(--accent)] bg-[var(--bg-canvas)]/90 backdrop-blur-md animate-modal-enter">
          <div className="flex h-12 w-12 items-center justify-center rounded-2xl bg-[var(--accent-soft)] text-[var(--accent)]">
            <FileUp className="h-6 w-6" />
          </div>
          <div className="mt-3 text-[15px] font-semibold text-[var(--text-primary)]">
            {t("library.dropTitle")}
          </div>
          <div className="mt-1 text-[12.5px] text-[var(--text-secondary)]">
            {t("library.dropHint")}
          </div>
        </div>
      )}
    </div>
  );
}

function CategoryTab({
  label,
  count,
  active,
  onClick,
}: {
  label: string;
  count: number;
  active: boolean;
  onClick: () => void;
}) {
  return (
    <button
      type="button"
      onClick={onClick}
      className={`inline-flex h-7 shrink-0 items-center gap-1.5 rounded-full px-3 text-[12px] font-medium transition-colors ${
        active
          ? "bg-[var(--accent-soft)] text-[var(--accent)]"
          : "text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
      }`}
    >
      <span>{label}</span>
      <span className="text-[10.5px] opacity-80 tabular-nums">{count}</span>
    </button>
  );
}

function RatingSelect({ label, value, onChange }: { label: string; value: number; onChange: (value: number) => void }) {
  const { lang } = useI18n();
  return (
    <OptionSelect
      label={label}
      value={String(value)}
      onChange={(v) => onChange(Number(v))}
      className="w-[84px] tabular-nums"
      options={RATING_STEPS.map((step) => ({ value: String(step), label: `${step.toLocaleString(lang)} ★` }))}
    />
  );
}

/** A titled block inside the filter popover. */
function FilterSection({ title, hint, children }: { title: string; hint?: string; children: ReactNode }) {
  return (
    <section className="flex flex-col gap-2">
      <div className="flex items-baseline justify-between gap-3">
        <span className="text-caption font-semibold tracking-wide text-faint uppercase">{title}</span>
        {hint && <span className="truncate text-caption text-faint">{hint}</span>}
      </div>
      {children}
    </section>
  );
}

const TRI_STATE_TEXT: Record<TriState, MessageKey> = { ANY: "library.triAny", INCLUDE: "library.triIncluded", EXCLUDE: "library.triExcluded" };

/** Android's tri-state filter row as a chip: a check when included, a cross and strike when excluded. */
function TriStateChip({ label, state, onClick }: { label: string; state: TriState; onClick: () => void }) {
  const { t } = useI18n();
  const description = t("library.triStateLabel", { label, state: t(TRI_STATE_TEXT[state]) });
  return (
    <button
      type="button"
      onClick={onClick}
      aria-label={description}
      title={description}
      className={`inline-flex h-7 items-center gap-1 rounded-full border px-2.5 text-[11.5px] font-medium capitalize transition-colors ${
        state === "INCLUDE"
          ? "border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]"
          : state === "EXCLUDE"
            ? "border-[var(--danger)]/60 bg-[var(--danger)]/10 text-[var(--danger)]"
            : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
      }`}
    >
      {state === "INCLUDE" && <Check className="h-3 w-3" aria-hidden />}
      {state === "EXCLUDE" && <X className="h-3 w-3" aria-hidden />}
      <span className={state === "EXCLUDE" ? "line-through" : undefined}>{label}</span>
    </button>
  );
}

function FilterChip({
  label,
  active,
  onClick,
}: {
  label: string;
  active: boolean;
  onClick: () => void;
}) {
  return (
    <button
      type="button"
      onClick={onClick}
      aria-pressed={active}
      className={`inline-flex h-7 items-center gap-1 rounded-full border px-2.5 text-[11.5px] font-medium capitalize transition-colors ${
        active
          ? "border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]"
          : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
      }`}
    >
      {active && <Check className="h-3 w-3" aria-hidden />}
      {label}
    </button>
  );
}
