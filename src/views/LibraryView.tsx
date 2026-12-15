import { useEffect, useMemo, useRef, useState } from "react";
import { getCurrentWindow } from "@tauri-apps/api/window";
import {
  ArrowDown,
  ArrowDownWideNarrow,
  ArrowUp,
  ArrowUpNarrowWide,
  BarChart3,
  BookCheck,
  BookX,
  Check,
  CheckSquare,
  Download,
  EyeOff,
  FileUp,
  Folder,
  FolderPlus,
  LayoutGrid,
  Library,
  List,
  Lock,
  Pencil,
  Play,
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
import { CoverCard } from "../components/CoverCard";
import { EmptyState } from "../components/EmptyState";
import { LibraryUpdateButton } from "../components/LibraryUpdateButton";
import { HiddenShelvesButton } from "../components/HiddenShelvesButton";
import { LibraryStatsModal } from "../components/LibraryStatsModal";
import { ConfirmDialog } from "../components/ConfirmDialog";
import { ModalDialog } from "../components/ModalDialog";
import { CoverImage } from "../components/CoverImage";
import { useToast } from "../components/Toast";
import { useScrollMemory } from "../utils/scrollMemory";
import { CARD_SIZE_MIN_PX, useDesktopPrefs, type CardSizePreset } from "../utils/desktopPrefs";
import {
  LIBRARY_ADULT_FILTERS,
  LIBRARY_SORTS,
  LIBRARY_STATUSES,
  LIBRARY_TYPES,
  RATING_MAX,
  RATING_MIN,
  bookType,
  cycleStatus,
  filterLibrary,
  inLibraryTab,
  ratingRangeActive,
  statusState,
  totalOf,
  unreadOf,
  type LibraryAdultFilter,
  type LibrarySort,
  type LibraryTab,
  type LibraryTypeFilter,
  type TriState,
} from "../utils/libraryFilters";
import { open } from "@tauri-apps/plugin-dialog";

const LIBRARY_VIEW_KEY = "grimoire.library-view";
const TYPE_LABELS: Record<LibraryTypeFilter, string> = { ALL: "All types", WEB: "Web novels", EPUB: "EPUB", TXT: "TXT" };
const ADULT_LABELS: Record<LibraryAdultFilter, string> = { ANY: "Any content", HIDE: "Hide 18+", ONLY: "Only 18+" };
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

function plural(count: number, noun: string): string {
  return `${count} ${noun}${count === 1 ? "" : "s"}`;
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
      notifyOnly: saved.notifyOnly === true,
      autoDownloadOnly: saved.autoDownloadOnly === true,
      adultFilter: LIBRARY_ADULT_FILTERS.find((value) => value === saved.adultFilter) ?? "ANY",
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
  const [notifyOnly, setNotifyOnly] = useState(savedView?.notifyOnly ?? false);
  const [autoDownloadOnly, setAutoDownloadOnly] = useState(savedView?.autoDownloadOnly ?? false);
  const [adultFilter, setAdultFilter] = useState<LibraryAdultFilter>(savedView?.adultFilter ?? "ANY");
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
  const [showBulkCatMenu, setShowBulkCatMenu] = useState(false);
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
            showToast("Drop an .epub or .txt file to import it", "info");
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
    const close = () => {
      setContextMenu(null);
      setShowBulkCatMenu(false);
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        if (showCategoriesModal || showStatsModal || confirmRemoveBook || confirmDeleteCat || confirmBulkRemove || preview) {
          return;
        }
        if (contextMenu || showBulkCatMenu) {
          e.preventDefault();
          e.stopPropagation();
          setContextMenu(null);
          setShowBulkCatMenu(false);
        } else if (showFilters) {
          e.preventDefault();
          e.stopPropagation();
          setShowFilters(false);
        } else if (selectMode) {
          e.preventDefault();
          e.stopPropagation();
          setSelectMode(false);
          setSelectedBookKeys(new Set());
        }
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
    showBulkCatMenu,
    showFilters,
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
        notifyOnly,
        autoDownloadOnly,
        adultFilter,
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
    notifyOnly,
    autoDownloadOnly,
    adultFilter,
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
        name: id === "0" ? "Local books" : names.get(id) ?? `Source ${id.slice(0, 6)}`,
      }))
      .sort((a, b) => a.name.localeCompare(b.name));
  }, [state.library, state.sources]);

  const activeFilterCount =
    (unreadOnly ? 1 : 0) +
    (downloadedOnly ? 1 : 0) +
    (notifyOnly ? 1 : 0) +
    (autoDownloadOnly ? 1 : 0) +
    (adultFilter !== "ANY" ? 1 : 0) +
    (statusInclude.length + statusExclude.length > 0 ? 1 : 0) +
    (typeFilter !== "ALL" ? 1 : 0) +
    (sourceFilter !== "ALL" ? 1 : 0) +
    (ratingRangeActive(ratingMin, ratingMax) ? 1 : 0);

  const hiddenCategories = useMemo(() => new Set(state.categories.filter((c) => c.isHidden).map((c) => c.id)), [state.categories]);
  const adultSourceIds = useMemo(
    () => new Set(state.sources.filter((s) => s.adult).map((s) => s.sourceId)),
    [state.sources],
  );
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
        notifyOnly,
        autoDownloadOnly,
        statusInclude,
        statusExclude,
        type: typeFilter,
        source: sourceFilter,
        ratingMin,
        ratingMax,
        adult: adultFilter,
        adultSourceIds,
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
      notifyOnly,
      autoDownloadOnly,
      statusInclude,
      statusExclude,
      typeFilter,
      sourceFilter,
      ratingMin,
      ratingMax,
      adultFilter,
      adultSourceIds,
      query,
      sortBy,
      sortAsc,
    ],
  );

  /** EPUB follows Android's EPUB badge toggle; TXT books keep their plain label. */
  const localBadge = (book: SavedBook): "EPUB" | "TXT" | null => {
    const type = bookType(book);
    if (type === "EPUB") return desktopPrefs.showEpubBadge ? "EPUB" : null;
    return type === "TXT" ? "TXT" : null;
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
    setNotifyOnly(false);
    setAutoDownloadOnly(false);
    setAdultFilter("ANY");
    setStatusInclude([]);
    setStatusExclude([]);
    setTypeFilter("ALL");
    setSourceFilter("ALL");
    setRatingMin(RATING_MIN);
    setRatingMax(RATING_MAX);
  };

  async function chooseBook() {
    const path = await open({ multiple: false, directory: false, filters: [{ name: "Books", extensions: ["epub", "txt"] }] });
    if (typeof path === "string") await rpc("prepareBookImport", { path });
  }

  return (
    <div className="relative flex h-full flex-col">
      <HeaderBar
        left={
          <div className="flex items-baseline gap-2" data-tauri-drag-region>
            <h1 className="text-[15px] font-semibold tracking-[-0.015em]" data-tauri-drag-region>
              Library
            </h1>
            {scopeCount > 0 && (
              <span className="text-[12px] tabular-nums text-[var(--text-muted)]">
                {filtered.length}
                {filtered.length !== scopeCount ? ` / ${scopeCount}` : ""}
              </span>
            )}
          </div>
        }
        right={
          <div className="flex items-center gap-1.5">
            <HiddenShelvesButton state={state} />
            <button type="button" title="Import EPUB or TXT" aria-label="Import EPUB or TXT" data-tour="library-import"
              disabled={state.busy} onClick={() => void chooseBook()}
              className="flex h-8 w-8 items-center justify-center rounded-full border border-[var(--border-hairline)] hover:bg-[var(--row-hover)] disabled:opacity-50">
              <FileUp className="h-3.5 w-3.5" />
            </button>
            {state.library.length > 0 && <>
              <button
                type="button"
                title="Library statistics"
                aria-label="Library statistics"
                onClick={() => setShowStatsModal(true)}
                className="flex h-8 w-8 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
              >
                <BarChart3 className="h-3.5 w-3.5" />
              </button>
              <button
                type="button"
                title={selectMode ? "Exit selection mode" : "Select multiple books"}
                aria-label={selectMode ? "Exit selection mode" : "Select multiple books"}
                aria-pressed={selectMode}
                data-tour="library-select"
                onClick={() => {
                  setSelectMode((v) => {
                    if (v) setSelectedBookKeys(new Set());
                    return !v;
                  });
                }}
                className={`flex h-8 w-8 items-center justify-center rounded-full border transition-colors ${
                  selectMode
                    ? "border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]"
                    : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
                }`}
              >
                <CheckSquare className="h-3.5 w-3.5" />
              </button>
              <span data-tour="library-update" className="inline-flex">
              <LibraryUpdateButton
                state={state}
                categoryId={activeCategory === "ALL" ? null : activeCategory === "NONE" ? UNCATEGORIZED_ID : activeCategory}
                label={
                  activeCategory === "ALL"
                    ? "Update"
                    : activeCategory === "NONE"
                      ? "Update uncategorized"
                      : "Update category"
                }
              />
              </span>
              <SearchPill
                value={query}
                onChange={setQuery}
                placeholder="Search library…"
                className="w-[210px]"
                tourTarget="library-search"
              />
              <button
                type="button"
                title="Filter & sort"
                data-tour="library-filter"
                onClick={() => setShowFilters((v) => !v)}
                className={`relative flex h-8 w-8 items-center justify-center rounded-full border transition-colors ${
                  showFilters || activeFilterCount > 0
                    ? "border-[var(--accent)]/50 bg-[var(--accent-soft)] text-[var(--accent)]"
                    : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
                }`}
              >
                <SlidersHorizontal className="h-3.5 w-3.5" />
                {activeFilterCount > 0 && (
                  <span className="absolute -right-0.5 -top-0.5 flex h-3.5 w-3.5 items-center justify-center rounded-full bg-[var(--accent)] text-[9px] font-bold text-[var(--accent-fg)]">
                    {activeFilterCount}
                  </span>
                )}
              </button>
              <button
                type="button"
                title={viewMode === "GRID" ? "Switch to list view" : "Switch to grid view"}
                onClick={() => setViewMode((m) => (m === "GRID" ? "LIST" : "GRID"))}
                className="flex h-8 w-8 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
              >
                {viewMode === "GRID" ? <List className="h-3.5 w-3.5" /> : <LayoutGrid className="h-3.5 w-3.5" />}
              </button>
            </>}
          </div>
        }
      />

      {/* Category tabs strip */}
      {state.library.length > 0 && (
        <div className="flex items-center gap-1.5 overflow-x-auto border-b border-[var(--border-hairline)] px-6 py-2">
          {tabs.map((tab) => (
            <CategoryTab
              key={tab}
              label={
                tab === "ALL"
                  ? "All"
                  : tab === "NONE"
                    ? "Uncategorized"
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
            title="Manage categories"
            data-tour="library-categories"
            className="ml-auto inline-flex h-7 shrink-0 items-center gap-1 rounded-full border border-[var(--border-hairline)] px-2.5 text-[11.5px] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
          >
            <FolderPlus className="h-3 w-3" />
            Categories
          </button>
        </div>
      )}

      {/* Filter & Sort Popover */}
      {showFilters && (
        <div
          onClick={(e) => e.stopPropagation()}
          className="absolute right-5 top-[58px] z-30 max-h-[calc(100vh-84px)] w-[328px] overflow-y-auto rounded-2xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] p-4 shadow-2xl animate-modal-enter"
        >
          <div className="flex items-center justify-between">
            <span className="text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
              Sort by
            </span>
            <button
              type="button"
              onClick={() => setSortAsc((v) => !v)}
              className="inline-flex items-center gap-1 rounded-md px-2 py-0.5 text-[11.5px] text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
            >
              {sortAsc ? <ArrowUpNarrowWide className="h-3.5 w-3.5" /> : <ArrowDownWideNarrow className="h-3.5 w-3.5" />}
              {sortAsc ? "Ascending" : "Descending"}
            </button>
          </div>
          <div className="mt-2 grid grid-cols-2 gap-1.5">
            {LIBRARY_SORTS.map(([key, label]) => (
              <button
                key={key}
                type="button"
                aria-pressed={sortBy === key}
                onClick={() => setSortBy(key)}
                className={`h-8 rounded-lg border px-2.5 text-left text-[12px] font-medium transition-colors ${
                  sortBy === key
                    ? "border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]"
                    : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                }`}
              >
                {label}
              </button>
            ))}
          </div>

          <div className="mt-4 text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
            Filters
          </div>
          <div className="mt-2 flex flex-wrap gap-1.5">
            <FilterChip label="Unread" active={unreadOnly} onClick={() => setUnreadOnly((v) => !v)} />
            <FilterChip
              label="Downloaded"
              active={downloadedOnly}
              onClick={() => setDownloadedOnly((v) => !v)}
            />
            <FilterChip
              label="Notifications on"
              active={notifyOnly}
              onClick={() => setNotifyOnly((v) => !v)}
            />
            <FilterChip
              label="Auto-download on"
              active={autoDownloadOnly}
              onClick={() => setAutoDownloadOnly((v) => !v)}
            />
          </div>

          <div className="mt-2.5 flex flex-wrap gap-1.5">
            {LIBRARY_TYPES.map((t) => (
              <FilterChip
                key={t}
                label={TYPE_LABELS[t]}
                active={typeFilter === t}
                onClick={() => setTypeFilter(t)}
              />
            ))}
          </div>

          <div className="mt-2.5 flex flex-wrap gap-1.5">
            {LIBRARY_ADULT_FILTERS.map((a) => (
              <FilterChip
                key={a}
                label={ADULT_LABELS[a]}
                active={adultFilter === a}
                onClick={() => setAdultFilter(a)}
              />
            ))}
          </div>

          <div className="mt-3">
            <div className="flex items-baseline justify-between">
              <span className="text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">Your rating</span>
              <span className="text-[11px] text-[var(--text-muted)]">
                {ratingRangeActive(ratingMin, ratingMax) ? "Unrated novels hidden" : "Any rating"}
              </span>
            </div>
            <div className="mt-1.5 flex items-center gap-2 text-[12px] text-[var(--text-secondary)]">
              <RatingSelect
                label="Lowest rating"
                value={ratingMin}
                onChange={(value) => {
                  setRatingMin(value);
                  if (value > ratingMax) setRatingMax(value);
                }}
              />
              <span aria-hidden>to</span>
              <RatingSelect
                label="Highest rating"
                value={ratingMax}
                onChange={(value) => {
                  setRatingMax(value);
                  if (value < ratingMin) setRatingMin(value);
                }}
              />
            </div>
          </div>

          <div className="mt-3">
            <div className="flex items-baseline justify-between">
              <span className="text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">Status</span>
              <span className="text-[11px] text-[var(--text-muted)]">Click to include, again to exclude</span>
            </div>
            <div className="mt-1.5 flex flex-wrap gap-1.5">
              {LIBRARY_STATUSES.map((st) => (
                <TriStateChip
                  key={st}
                  label={st.toLowerCase().replace("_", " ")}
                  state={statusState(st, statusInclude, statusExclude)}
                  onClick={() => {
                    const next = cycleStatus(st, statusInclude, statusExclude);
                    setStatusInclude(next.include);
                    setStatusExclude(next.exclude);
                  }}
                />
              ))}
            </div>
          </div>

          {librarySources.length > 1 && (
            <div className="mt-3">
              <label className="flex flex-col gap-1">
                <span className="text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
                  Source
                </span>
                <select
                  value={sourceFilter}
                  onChange={(e) => setSourceFilter(e.target.value)}
                  className="h-8 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2.5 text-[12px] text-[var(--text-primary)] focus:border-[var(--accent)] focus:outline-none"
                >
                  <option value="ALL" className="bg-[var(--bg-canvas)]">All sources</option>
                  {librarySources.map((s) => (
                    <option key={s.id} value={s.id} className="bg-[var(--bg-canvas)]">
                      {s.name}
                    </option>
                  ))}
                </select>
              </label>
            </div>
          )}

          {activeFilterCount > 0 && (
            <button
              type="button"
              onClick={resetAllFilters}
              className="mt-2.5 text-[12px] font-medium text-[var(--accent)] hover:underline"
            >
              Reset filters
            </button>
          )}

          {/* Display density & badges */}
          <div className="mt-4 border-t border-[var(--border-hairline)] pt-3.5">
            <div className="text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
              Display & badges
            </div>
            <div className="mt-2 inline-flex w-full rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] p-0.5">
              {(Object.keys(CARD_SIZE_MIN_PX) as CardSizePreset[]).map((size) => (
                <button
                  key={size}
                  type="button"
                  aria-pressed={desktopPrefs.cardSize === size}
                  onClick={() => updateDesktopPrefs({ cardSize: size })}
                  className={`h-7 flex-1 rounded-md text-[11.5px] font-medium transition-colors ${
                    desktopPrefs.cardSize === size
                      ? "bg-[var(--bg-elevated)] text-[var(--accent)] shadow-xs"
                      : "text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                  }`}
                >
                  {CARD_SIZE_MIN_PX[size].label}
                </button>
              ))}
            </div>
            <div className="mt-2.5 flex flex-wrap gap-1.5">
              <FilterChip
                label="Unread badge"
                active={desktopPrefs.showUnreadBadge}
                onClick={() => updateDesktopPrefs({ showUnreadBadge: !desktopPrefs.showUnreadBadge })}
              />
              <FilterChip
                label="Download badge"
                active={desktopPrefs.showDownloadedBadge}
                onClick={() => updateDesktopPrefs({ showDownloadedBadge: !desktopPrefs.showDownloadedBadge })}
              />
              <FilterChip
                label="Rating badge"
                active={desktopPrefs.showRatingBadge}
                onClick={() => updateDesktopPrefs({ showRatingBadge: !desktopPrefs.showRatingBadge })}
              />
              <FilterChip
                label="Locked badge"
                active={desktopPrefs.showLockedBadge}
                onClick={() => updateDesktopPrefs({ showLockedBadge: !desktopPrefs.showLockedBadge })}
              />
              <FilterChip
                label="EPUB badge"
                active={desktopPrefs.showEpubBadge}
                onClick={() => updateDesktopPrefs({ showEpubBadge: !desktopPrefs.showEpubBadge })}
              />
            </div>
            <div className="mt-3 text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
              Tabs & totals
            </div>
            <div className="mt-2 flex flex-wrap gap-1.5">
              <FilterChip
                label="All tab"
                active={desktopPrefs.showAllTab}
                onClick={() => updateDesktopPrefs({ showAllTab: !desktopPrefs.showAllTab })}
              />
              {state.hiddenShelvesUnlocked && hiddenCategories.size > 0 && (
                <FilterChip
                  label="Hidden shelves in All"
                  active={desktopPrefs.includeHiddenInAll}
                  onClick={() => updateDesktopPrefs({ includeHiddenInAll: !desktopPrefs.includeHiddenInAll })}
                />
              )}
              <FilterChip
                label="Locked chapters in totals"
                active={desktopPrefs.includeLockedInTotals}
                onClick={() => updateDesktopPrefs({ includeLockedInTotals: !desktopPrefs.includeLockedInTotals })}
              />
            </div>
          </div>
        </div>
      )}

      {preview && (
        <ConfirmDialog title="Import book"
          message={`${preview.title}${preview.author ? ` by ${preview.author}` : ""} · ${preview.chapterCount} ${preview.chapterCount === 1 ? "chapter" : "chapters"}`}
          confirmLabel="Add to library" tone="accent"
          onCancel={() => void rpc("cancelBookImport")}
          onConfirm={() => void rpc("confirmBookImport")} />
      )}

      {/* Main Content */}
      <div
        ref={scrollRef}
        className="flex-1 overflow-y-auto px-6 py-5 animate-view-enter"
        onClick={() => showFilters && setShowFilters(false)}
      >
        {state.library.length === 0 ? (
          <EmptyState
            icon={Library}
            title="Your library is empty"
            subtitle="Browse a source or import an EPUB or TXT file."
            actionLabel="Browse sources"
            onAction={() => rpc("showBrowse")}
          />
        ) : filtered.length === 0 ? (
          <EmptyState
            icon={SearchX}
            title="No matching books"
            subtitle="Try clearing your search, switching categories, or resetting filters."
            actionLabel="Reset view"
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
                  localType={localBadge(book)}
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
              const local = localBadge(book);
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
                      aria-label={isSelected ? `Deselect ${book.novel.title}` : `Select ${book.novel.title}`}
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
                    className="flex min-w-0 flex-1 items-center gap-3.5 text-left"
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
                          {book.readCount}/{total} read ({pct}%)
                        </span>
                      </div>
                    </div>
                  </button>

                  <div className="flex shrink-0 items-center gap-2">
                    {local && (
                      <span className="rounded-md bg-[var(--bg-elevated)] px-1.5 py-0.5 text-[10px] font-semibold uppercase tracking-wide text-[var(--text-secondary)]">
                        {local}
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
            className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-left hover:bg-[var(--row-hover)]"
          >
            <Play className="h-3.5 w-3.5 text-[var(--accent)]" />
            Resume reading
          </button>
          <button
            type="button"
            onClick={() => {
              const b = contextMenu.book;
              setContextMenu(null);
              openBook(b);
            }}
            className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-left hover:bg-[var(--row-hover)]"
          >
            <Folder className="h-3.5 w-3.5 text-[var(--text-secondary)]" />
            Open details
          </button>

          {state.categories.length > 0 && (
            <div className="my-1 border-t border-[var(--border-hairline)] pt-1">
              <div className="px-2.5 py-1 text-[10.5px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
                Category
              </div>
              <button
                type="button"
                onClick={() => {
                  const b = contextMenu.book;
                  setContextMenu(null);
                  rpc("setBookCategory", { sourceId: b.sourceId, novelUrl: b.novelUrl, categoryId: null });
                }}
                className={`flex w-full items-center justify-between rounded-lg px-2.5 py-1 text-left hover:bg-[var(--row-hover)] ${
                  contextMenu.book.categoryId == null ? "text-[var(--accent)] font-medium" : ""
                }`}
              >
                None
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
                  className={`flex w-full items-center justify-between rounded-lg px-2.5 py-1 text-left hover:bg-[var(--row-hover)] ${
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
              className="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-left text-[var(--danger)] hover:bg-[var(--danger-soft)]"
            >
              <Trash2 className="h-3.5 w-3.5" />
              Remove from library
            </button>
          </div>
        </div>
      )}

      {/* Manage Categories modal */}
      {showCategoriesModal && (
        <ModalDialog
          title="Manage categories"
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
                  if (!/^\d{6,12}$/.test(pin)) {
                    showToast("Use 6 to 12 digits for your hidden shelves PIN", "info");
                    return;
                  }
                  if (shelfPinPrompt.create && pin !== shelfPinConfirm.trim()) {
                    showToast("PIN entries do not match", "error");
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
                    ? `Set a hidden shelves PIN to hide "${shelfPinPrompt.catName}"`
                    : `Enter PIN to ${shelfPinPrompt.targetHidden ? "hide" : "unhide"} "${shelfPinPrompt.catName}"`}
                </div>
                <p className="mt-0.5 text-[11.5px] text-[var(--text-secondary)]">
                  {shelfPinPrompt.create
                    ? "Choose 6–12 digits and confirm it. There is no PIN recovery if forgotten."
                    : "Unlock hidden shelves first to change shelf visibility."}
                </p>
                <div className="mt-2.5 flex flex-col gap-2">
                  <input
                    type="password"
                    inputMode="numeric"
                    autoFocus
                    aria-label="Hidden shelves PIN"
                    value={shelfPinInput}
                    onChange={(e) => setShelfPinInput(e.target.value.replace(/\D/g, "").slice(0, 12))}
                    placeholder="PIN (6–12 digits)"
                    className="h-8 w-full rounded-lg border border-[var(--border-strong)] bg-[var(--bg-canvas)] px-2.5 text-[12.5px] tracking-widest focus:border-[var(--accent)] focus:outline-none"
                  />
                  {shelfPinPrompt.create && (
                    <input
                      type="password"
                      inputMode="numeric"
                      aria-label="Confirm hidden shelves PIN"
                      value={shelfPinConfirm}
                      onChange={(e) => setShelfPinConfirm(e.target.value.replace(/\D/g, "").slice(0, 12))}
                      placeholder="Confirm PIN"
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
                      Cancel
                    </button>
                    <button
                      type="submit"
                      disabled={
                        state.busy ||
                        shelfPinInput.length < 6 ||
                        (shelfPinPrompt.create && shelfPinConfirm.length < 6)
                      }
                      className="h-8 rounded-full bg-[var(--accent)] px-3.5 text-[11.5px] font-medium text-[var(--accent-fg)] disabled:opacity-40"
                    >
                      {shelfPinPrompt.create ? "Set PIN & hide" : "Unlock"}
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
                  showToast(`A category named "${name}" already exists`, "error");
                  return;
                }
                setNewCategoryName("");
                const submission = ++categorySubmission.current;
                void rpc("createCategory", { name })
                  .then(() => showToast(`Created category "${name}"`, "success"))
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
                placeholder="New category name…"
                className="h-9 flex-1 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-canvas)] px-3 text-[13px] focus:border-[var(--accent)] focus:outline-none"
              />
              <button
                type="submit"
                disabled={!newCategoryName.trim()}
                className="h-9 rounded-full bg-[var(--accent)] px-4 text-[12.5px] font-medium text-[var(--accent-fg)] disabled:opacity-40"
              >
                Add
              </button>
            </form>

            {state.categories.length === 0 ? (
              <p className="py-3 text-center text-[12.5px] text-[var(--text-secondary)]">
                No categories yet. Create one to organize your library.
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
                              showToast(`A category named "${n}" already exists`, "error");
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
                            Save
                          </button>
                        </form>
                      ) : (
                        <>
                          <div className="flex flex-col">
                            <button
                              type="button"
                              disabled={idx === 0}
                              aria-label={`Move ${cat.name} up`}
                              title="Move up"
                              onClick={() => moveCat(-1)}
                              className="flex h-4 w-5 items-center justify-center rounded text-[var(--text-muted)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-25"
                            >
                              <ArrowUp className="h-3 w-3" />
                            </button>
                            <button
                              type="button"
                              disabled={idx === state.categories.length - 1}
                              aria-label={`Move ${cat.name} down`}
                              title="Move down"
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
                                  Default
                                </span>
                              )}
                              {cat.isHidden && (
                                <span className="rounded bg-[var(--warn-soft)] px-1.5 py-0.2 text-[10px] font-medium text-[var(--warn)]">
                                  Hidden
                                </span>
                              )}
                            </div>
                          </div>
                          {!cat.isHidden && (
                            <button
                              type="button"
                              title={cat.isDefault ? "Clear default shelf" : "Set as default shelf"}
                              aria-label={cat.isDefault ? `Clear ${cat.name} as default` : `Set ${cat.name} as default`}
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
                                ? "Set a hidden shelf PIN to hide this shelf"
                                : !state.hiddenShelvesUnlocked
                                  ? "Unlock hidden shelves to change visibility"
                                  : cat.isHidden
                                    ? "Make shelf visible"
                                    : "Hide shelf behind PIN"
                            }
                            aria-label={cat.isHidden ? `Unhide ${cat.name}` : `Hide ${cat.name}`}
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
                            aria-label={`Rename ${cat.name}`}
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
                            aria-label={`Delete ${cat.name}`}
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
          title="Remove from library?"
          message={`Remove "${confirmRemoveBook.novel.title}" from your library? Downloaded chapters and reading progress stay stored until deleted.`}
          confirmLabel="Remove"
          onCancel={() => setConfirmRemoveBook(null)}
          onConfirm={() => {
            const target = confirmRemoveBook;
            setConfirmRemoveBook(null);
            void rpc("removeFromLibrary", { sourceId: target.sourceId, novelUrl: target.novelUrl })
              .then(() => showToast(`Removed "${target.novel.title}" from library`, "info"))
              .catch(() => {});
          }}
        />
      )}

      {confirmDeleteCat && (
        <ConfirmDialog
          title={`Delete "${confirmDeleteCat.name}"?`}
          message="Books in this category will remain in your library under no category."
          confirmLabel="Delete"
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
          title={`Remove ${confirmBulkRemove.length} ${confirmBulkRemove.length === 1 ? "book" : "books"} from library?`}
          message="Downloaded chapters and reading progress stay stored locally until deleted."
          confirmLabel="Remove"
          onCancel={() => setConfirmBulkRemove(null)}
          onConfirm={() => {
            const targets = confirmBulkRemove;
            setConfirmBulkRemove(null);
            setSelectMode(false);
            setSelectedBookKeys(new Set());
            void rpc("bulkRemoveFromLibrary", {
              books: targets.map((b) => ({ sourceId: b.sourceId, novelUrl: b.novelUrl })),
            })
              .then(() => showToast(`Removed ${targets.length} ${targets.length === 1 ? "book" : "books"}`, "info"))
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

      {/* Floating bulk selection bar */}
      {selectMode && (() => {
        // Selection outlives filter changes, so act on every selected book, not only the ones still shown.
        const selectedBooks = state.library.filter((b) => selectedBookKeys.has(bookKey(b)));
        const finishSelect = () => {
          setSelectMode(false);
          setSelectedBookKeys(new Set());
          setShowBulkCatMenu(false);
        };
        return (
          <div
            role="region"
            aria-label="Selected library books"
            onClick={(e) => e.stopPropagation()}
            className="fixed bottom-5 left-1/2 z-30 flex w-max max-w-[calc(100vw-48px)] -translate-x-1/2 flex-wrap items-center gap-1.5 whitespace-nowrap rounded-2xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3 py-2 text-[12px] shadow-2xl animate-modal-enter"
          >
            <span className="px-1.5 font-semibold tabular-nums text-[var(--accent)]">
              {selectedBooks.length} selected
            </span>
            <button
              type="button"
              onClick={() => setSelectedBookKeys(new Set(filtered.map(bookKey)))}
              className="rounded-lg px-2 py-1 text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
            >
              Select visible ({filtered.length})
            </button>
            <div className="mx-0.5 h-4 w-px bg-[var(--border-hairline)]" />
            {state.categories.length > 0 && (
              <div className="relative">
                <button
                  type="button"
                  disabled={selectedBooks.length === 0 || state.busy}
                  onClick={() => setShowBulkCatMenu((v) => !v)}
                  className="inline-flex h-7.5 items-center gap-1.5 rounded-lg px-2.5 text-[var(--text-primary)] hover:bg-[var(--row-hover)] disabled:opacity-40"
                >
                  <Folder className="h-3.5 w-3.5 text-[var(--accent)]" />
                  Move to shelf
                </button>
                {showBulkCatMenu && (
                  <div className="absolute bottom-full left-0 mb-2 w-[200px] rounded-xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] p-1.5 shadow-2xl">
                    <button
                      type="button"
                      onClick={() => {
                        void rpc("bulkSetBookCategory", {
                          books: selectedBooks.map((b) => ({ sourceId: b.sourceId, novelUrl: b.novelUrl })),
                          categoryId: null,
                        })
                          .then(() => showToast(`Moved ${selectedBooks.length} books to uncategorized`, "success"))
                          .catch(() => {});
                        finishSelect();
                      }}
                      className="flex w-full items-center rounded-lg px-2.5 py-1.5 text-left text-[12px] hover:bg-[var(--row-hover)]"
                    >
                      None (uncategorized)
                    </button>
                    {state.categories.map((cat) => (
                      <button
                        key={cat.id}
                        type="button"
                        onClick={() => {
                          void rpc("bulkSetBookCategory", {
                            books: selectedBooks.map((b) => ({ sourceId: b.sourceId, novelUrl: b.novelUrl })),
                            categoryId: cat.id,
                          })
                            .then(() => showToast(`Moved ${selectedBooks.length} books to "${cat.name}"`, "success"))
                            .catch(() => {});
                          finishSelect();
                        }}
                        className="flex w-full items-center rounded-lg px-2.5 py-1.5 text-left text-[12px] hover:bg-[var(--row-hover)]"
                      >
                        <span className="truncate">{cat.name}</span>
                      </button>
                    ))}
                  </div>
                )}
              </div>
            )}
            <button
              type="button"
              disabled={selectedBooks.length === 0 || state.busy}
              onClick={() => {
                void rpc("bulkMarkBooksRead", { books: bookRefs(selectedBooks), read: true })
                  .then(() => showToast(`Marked ${plural(selectedBooks.length, "book")} as read`, "success"))
                  .catch(() => {});
                finishSelect();
              }}
              className="inline-flex h-7.5 items-center gap-1.5 rounded-lg px-2.5 text-[var(--text-primary)] hover:bg-[var(--row-hover)] disabled:opacity-40"
            >
              <BookCheck className="h-3.5 w-3.5 text-[var(--accent)]" />
              Mark read
            </button>
            <button
              type="button"
              disabled={selectedBooks.length === 0 || state.busy}
              onClick={() => {
                void rpc("bulkMarkBooksRead", { books: bookRefs(selectedBooks), read: false })
                  .then(() => showToast(`Marked ${plural(selectedBooks.length, "book")} as unread`, "success"))
                  .catch(() => {});
                finishSelect();
              }}
              className="inline-flex h-7.5 items-center gap-1.5 rounded-lg px-2.5 text-[var(--text-primary)] hover:bg-[var(--row-hover)] disabled:opacity-40"
            >
              <BookX className="h-3.5 w-3.5 text-[var(--text-secondary)]" />
              Mark unread
            </button>
            {selectedBooks.some((b) => b.sourceId !== "0") && (
              <button
                type="button"
                disabled={state.busy || state.offline}
                title={state.offline ? "Go online to download chapters" : "Queue every unlocked chapter not yet saved"}
                onClick={() => {
                  const web = selectedBooks.filter((b) => b.sourceId !== "0");
                  void rpc("bulkDownloadBooks", { books: bookRefs(web) })
                    .then(() => showToast(`Queued downloads for ${plural(web.length, "book")}`, "success"))
                    .catch(() => {});
                  finishSelect();
                }}
                className="inline-flex h-7.5 items-center gap-1.5 rounded-lg px-2.5 text-[var(--text-primary)] hover:bg-[var(--row-hover)] disabled:opacity-40"
              >
                <Download className="h-3.5 w-3.5 text-[var(--accent)]" />
                Download
              </button>
            )}
            <button
              type="button"
              disabled={selectedBooks.length === 0 || state.busy}
              onClick={() => setConfirmBulkRemove(selectedBooks)}
              className="inline-flex h-7.5 items-center gap-1.5 rounded-lg px-2.5 text-[var(--danger)] hover:bg-[var(--danger-soft)] disabled:opacity-40"
            >
              <Trash2 className="h-3.5 w-3.5" />
              Remove
            </button>
            <button
              type="button"
              aria-label="Exit selection mode"
              onClick={finishSelect}
              className="ml-1 flex h-7 w-7 items-center justify-center rounded-full text-[var(--text-muted)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          </div>
        );
      })()}

      {/* Drag-and-drop EPUB / TXT import overlay */}
      {draggingImport && (
        <div className="pointer-events-none fixed inset-4 z-50 flex flex-col items-center justify-center rounded-2xl border-2 border-dashed border-[var(--accent)] bg-[var(--bg-canvas)]/90 backdrop-blur-md animate-modal-enter">
          <div className="flex h-12 w-12 items-center justify-center rounded-2xl bg-[var(--accent-soft)] text-[var(--accent)]">
            <FileUp className="h-6 w-6" />
          </div>
          <div className="mt-3 text-[15px] font-semibold text-[var(--text-primary)]">
            Drop EPUB or TXT to import
          </div>
          <div className="mt-1 text-[12.5px] text-[var(--text-secondary)]">
            Your book will be added to your local library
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
      <span className="text-[10.5px] opacity-70 tabular-nums">{count}</span>
    </button>
  );
}

function RatingSelect({ label, value, onChange }: { label: string; value: number; onChange: (value: number) => void }) {
  return (
    <select
      aria-label={label}
      value={value}
      onChange={(e) => onChange(Number(e.target.value))}
      className="h-7 rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2.5 text-[11.5px] font-medium text-[var(--text-primary)] tabular-nums focus:border-[var(--accent)] focus:outline-none"
    >
      {RATING_STEPS.map((step) => (
        <option key={step} value={step} className="bg-[var(--bg-canvas)]">
          {step} ★
        </option>
      ))}
    </select>
  );
}

const TRI_STATE_TEXT: Record<TriState, string> = { ANY: "any", INCLUDE: "included", EXCLUDE: "excluded" };

/** Android's tri-state filter row as a chip: a check when included, a cross and strike when excluded. */
function TriStateChip({ label, state, onClick }: { label: string; state: TriState; onClick: () => void }) {
  return (
    <button
      type="button"
      onClick={onClick}
      aria-label={`${label}: ${TRI_STATE_TEXT[state]}`}
      title={`${label}: ${TRI_STATE_TEXT[state]}`}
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
