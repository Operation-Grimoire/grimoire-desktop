import { bookLockerFile, downloadFailureKey } from "../utils/bookLocker";
import { useEffect, useLayoutEffect, useMemo, useRef, useState, type Dispatch, type MouseEvent, type ReactNode, type SetStateAction } from "react";
import { getCurrentWindow } from "@tauri-apps/api/window";
import {
  CheckSquare,
  ChevronDown,
  ChevronRight,
  Download,
  EyeOff,
  LayoutGrid,
  Library,
  List,
  Lock,
  MoreHorizontal,
  SearchX,
  Square,
  Star,
  X,
} from "lucide-react";
import { UNCATEGORIZED_ID, type DesktopCategory, type ReaderState, type SavedBook } from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { HeaderBar } from "../components/HeaderBar";
import { SearchPill } from "../components/SearchPill";
import { SortTrigger } from "../components/SortTrigger";
import { CoverCard } from "../components/CoverCard";
import { EmptyState } from "../components/EmptyState";
import { FilterChip } from "../components/FilterChip";
import { FiltersButton } from "../components/FiltersButton";
import { InfoTip } from "../components/InfoTip";
import { LibraryUpdateButton } from "../components/LibraryUpdateButton";
import { canRecoverPinInCloud, PinRecoveryHint, useHiddenShelves } from "../components/HiddenShelves";
import { ANY_PIN, NEW_PIN } from "../utils/system";
import { OptionSelect } from "../components/OptionSelect";
import { PointerMenu } from "../components/PointerMenu";
import { ScrollStrip } from "../components/ScrollStrip";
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
import { pageScroll, textField, wideToolbar } from "../components/page";
import { cn } from "@/lib/utils";
import { ModalDialog } from "../components/ModalDialog";
import { CoverImage } from "../components/CoverImage";
import { useToast } from "../components/Toast";
import { useLibraryRemoval } from "../components/useLibraryRemoval";
import { removalBook } from "../utils/libraryRemoval";
import { formatCount } from "../utils/format";
import { VirtualRows } from "./VirtualRows";
import { useScrollContainer } from "../utils/scrollMemory";
import { COLUMN_GAP, GRID_GAP, libraryLayout, libraryRows } from "../utils/virtualRows";
import { Checkbox } from "@/components/ui/checkbox";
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
  progressOf,
  ratingRangeActive,
  savedTriState,
  savedSourceIds,
  availableSourceIds,
  statusState,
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
      sourceIds: savedSourceIds(saved),
      ratingMin: ratingStep(saved.ratingMin) ?? ratingStep(saved.minRating) ?? RATING_MIN,
      ratingMax: ratingStep(saved.ratingMax) ?? RATING_MAX,
      viewMode: saved.viewMode === "LIST" ? "LIST" as const : "GRID" as const,
    };
  } catch {
    return null;
  }
}

interface SelectionAction {
  label: string;
  description?: string;
  disabled: boolean;
  destructive?: boolean;
  run: () => void;
}

export function LibraryView({
  state,
  coverBaseUrl,
}: {
  state: ReaderState;
  coverBaseUrl: string | null;
}) {
  const { t, lang } = useI18n();
  // Built once per language, not once per list row.
  const formats = useMemo(
    () => ({ number: new Intl.NumberFormat(lang).format, percent: new Intl.NumberFormat(lang, { style: "percent" }).format }),
    [lang],
  );
  const { showToast } = useToast();
  const [desktopPrefs, updateDesktopPrefs] = useDesktopPrefs();
  const { scrollRef, scroller } = useScrollContainer("library");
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
  const [sourceSelection, setSourceSelection] = useState<string[]>(savedView?.sourceIds ?? []);
  const [ratingMin, setRatingMin] = useState<number>(Math.min(savedView?.ratingMin ?? RATING_MIN, savedView?.ratingMax ?? RATING_MAX));
  const [ratingMax, setRatingMax] = useState<number>(savedView?.ratingMax ?? RATING_MAX);
  const [viewMode, setViewMode] = useState<"GRID" | "LIST">(savedView?.viewMode ?? "GRID");
  const [showFilters, setShowFilters] = useState(false);
  const [showCategoriesModal, setShowCategoriesModal] = useState(false);
  const [showStatsModal, setShowStatsModal] = useState(false);
  const [selectMode, setSelectMode] = useState(false);
  const [selectedBookKeys, setSelectedBookKeys] = useState<Set<string>>(() => new Set());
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
  const removal = useLibraryRemoval(state.cloud);
  const [confirmDeleteCat, setConfirmDeleteCat] = useState<{ id: number; name: string; isHidden: boolean } | null>(null);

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
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== "Escape") return;
      if (showCategoriesModal || showStatsModal || removal.asking || confirmDeleteCat || preview) {
        return;
      }
      // An open menu, popover or select closes itself first.
      if (document.querySelector('[role="menu"], [role="dialog"], [role="listbox"]')) return;
      if (selectMode) {
        e.preventDefault();
        e.stopPropagation();
        setSelectMode(false);
        setSelectedBookKeys(new Set());
      }
    };
    window.addEventListener("keydown", onKey, true);
    return () => {
      window.removeEventListener("keydown", onKey, true);
    };
  }, [
    selectMode,
    showCategoriesModal,
    showStatsModal,
    removal.asking,
    confirmDeleteCat,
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
      if (shelfPinPrompt.targetHidden) {
        showToast(t("library.categoryHiddenUnlocked", { name: shelfPinPrompt.catName }), "info", 5000, {
          label: t("hidden.lockAction"),
          onClick: () => void rpc("lockHiddenShelves").catch(() => {}),
        });
      }
      setShelfPinPrompt(null);
      setShelfPinInput("");
      setShelfPinConfirm("");
    }
  }, [shelfPinPrompt, state.hiddenShelvesUnlocked, showToast, t]);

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
        sourceIds: sourceSelection,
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
    sourceSelection,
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

  // Locking a hidden shelf may temporarily remove every book from a selected source.
  const sourceIds = useMemo(
    () => availableSourceIds(sourceSelection, librarySources),
    [sourceSelection, librarySources],
  );

  const activeFilterCount =
    (unreadOnly ? 1 : 0) +
    (downloadedOnly ? 1 : 0) +
    (notify !== "ANY" ? 1 : 0) +
    (autoDownload !== "ANY" ? 1 : 0) +
    (adult !== "ANY" ? 1 : 0) +
    (statusInclude.length + statusExclude.length > 0 ? 1 : 0) +
    (typeFilter !== "ALL" ? 1 : 0) +
    (sourceIds.length > 0 ? 1 : 0) +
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
        sourceIds,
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
      sourceIds,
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

  // Books whose file is only in the account's Book Locker.
  const locker = state.cloud?.email ? state.cloud.bookLocker : undefined;
  const lockerRef = useRef(locker);
  lockerRef.current = locker;
  const cloudOnly = (book: SavedBook) => {
    const file = bookLockerFile(locker, book.novelUrl, book.sourceId);
    return file?.inCloud && !file.local ? (file.transfer === "downloading" ? "downloading" as const : true) : false;
  };

  const openBook = (book: SavedBook) =>
    rpc("openSaved", { sourceId: book.sourceId, novelUrl: book.novelUrl });

  const resumeBook = async (book: SavedBook) => {
    const key = { sourceId: book.sourceId, novelUrl: book.novelUrl };
    if (book.sourceId !== "0" && cloudOnly(book)) {
      if (cloudOnly(book) === "downloading") return;
      const done = await rpc<boolean | null>("bookLockerDownload", { ...key, open: true });
      if (done === false) {
        // The reason the sidecar recorded for the book arrives with the state, around the answer.
        window.setTimeout(() => {
          const now = lockerRef.current;
          showToast(t(downloadFailureKey(bookLockerFile(now, book.novelUrl, book.sourceId))), "error");
        }, 50);
      }
    } else {
      await rpc("resumeSaved", key);
    }
  };

  const toggleBookSelected = (book: SavedBook) => {
    const key = bookKey(book);
    setSelectedBookKeys((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  };

  const clearFilters = () => {
    setUnreadOnly(false);
    setDownloadedOnly(false);
    setNotify("ANY");
    setAutoDownload("ANY");
    setAdult("ANY");
    setStatusInclude([]);
    setStatusExclude([]);
    setTypeFilter("ALL");
    setSourceSelection([]);
    setRatingMin(RATING_MIN);
    setRatingMax(RATING_MAX);
  };

  async function chooseBook() {
    const path = await open({ multiple: false, directory: false, filters: [{ name: t("library.books"), extensions: ["epub", "txt"] }] });
    if (typeof path === "string") await rpc("prepareBookImport", { path }).catch(() => {});
  }

  // Selection outlives filter changes, so act on every selected book, not only the ones still shown.
  const selectedBooks = selectMode ? state.library.filter((b) => selectedBookKeys.has(bookKey(b))) : [];
  const finishSelect = () => {
    setSelectMode(false);
    setSelectedBookKeys(new Set());
  };
  const noneSelected = selectedBooks.length === 0 || state.busy;
  /** Runs one engine call over the selection, reports it and leaves selection mode. */
  const runOnSelection = (method: string, params: Record<string, unknown>, books: SavedBook[], done: string) => {
    void rpc(method, { books: bookRefs(books), ...params })
      .then(() => showToast(done, "success"))
      .catch(() => {});
    finishSelect();
  };
  const moveSelection = (categoryId: number | null, done: string) =>
    runOnSelection("bulkSetBookCategory", { categoryId }, selectedBooks, done);
  const selectionCategoryItems = selectMode && (
    <>
      <DropdownMenuItem onSelect={() => moveSelection(null, t("library.movedUncategorized", { count: selectedBooks.length }))}>
        {t("library.noneUncategorized")}
      </DropdownMenuItem>
      {state.categories.map((cat) => (
        <DropdownMenuItem
          key={cat.id}
          onSelect={() => moveSelection(cat.id, t("library.movedTo", { count: selectedBooks.length, name: cat.name }))}
        >
          <span className="truncate">{cat.name}</span>
        </DropdownMenuItem>
      ))}
    </>
  );
  // A book that is one file (an import, or an EPUB from a source) has no chapters to queue: it is skipped, not counted.
  const wholeSourceIds = new Set(state.sources.filter((source) => source.epub).map((source) => source.sourceId));
  const webSelection = selectedBooks.filter((b) => b.sourceId !== "0" && !b.sourceOriginal && !wholeSourceIds.has(b.sourceId));
  const selectionActions: SelectionAction[] = [
    {
      label: t("library.markRead"),
      disabled: noneSelected,
      run: () => runOnSelection("bulkMarkBooksRead", { read: true }, selectedBooks, t("library.markedRead", { count: selectedBooks.length })),
    },
    {
      label: t("library.markUnread"),
      disabled: noneSelected,
      run: () => runOnSelection("bulkMarkBooksRead", { read: false }, selectedBooks, t("library.markedUnread", { count: selectedBooks.length })),
    },
    ...(webSelection.length > 0
      ? [
          {
            label: t("common.download"),
            description: state.offline ? t("library.goOnlineToDownload") : t("library.queueAllChapters"),
            disabled: state.busy || state.offline,
            run: () => runOnSelection("bulkDownloadBooks", {}, webSelection, t("library.queuedDownloads", { count: webSelection.length })),
          },
        ]
      : []),
    {
      label: t("common.remove"),
      destructive: true,
      disabled: noneSelected,
      run: () =>
        removal.remove(selectedBooks.map(removalBook), () => {
          setSelectMode(false);
          setSelectedBookKeys(new Set());
        }),
    },
  ];
  const sortLabel = LIBRARY_SORTS.find(([key]) => key === sortBy)?.[1] ?? LIBRARY_SORTS[0][1];
  const hiddenShelves = useHiddenShelves(state);
  const canRelock = hiddenShelves.available && state.hiddenShelvesUnlocked;

  return (
    <div className="relative flex h-full flex-col">
      {selectMode ? (
        <HeaderBar
          title={
            <div role="region" aria-label={t("library.selectionRegion")} className="flex min-w-0 items-center gap-2">
              <IconButton label={t("library.exitSelection")} onClick={finishSelect}>
                <X />
              </IconButton>
              <span className="shrink-0 text-body font-semibold tabular-nums">
                {t("common.selectedCount", { count: selectedBooks.length })}
              </span>
              <Button
                variant="ghost"
                size="sm"
                className="min-w-0 shrink"
                onClick={() => setSelectedBookKeys(new Set(filtered.map(bookKey)))}
              >
                <span className="truncate">{t("library.selectVisible", { count: filtered.length })}</span>
              </Button>
            </div>
          }
          actions={
            <>
              {/* Every action has its own button where they all fit, else they share one menu. */}
              <div className="flex items-center gap-1.5 @max-[800px]/header:hidden">
                {state.categories.length > 0 && (
                  <DropdownMenu>
                    <DropdownMenuTrigger asChild>
                      <Button variant="ghost" disabled={noneSelected}>
                        {t("library.category")}
                        <ChevronDown className="text-muted-foreground" />
                      </Button>
                    </DropdownMenuTrigger>
                    <DropdownMenuContent align="end" className="w-52">
                      {selectionCategoryItems}
                    </DropdownMenuContent>
                  </DropdownMenu>
                )}
                {selectionActions.map(({ label, description, disabled, destructive, run }) => (
                  <Button
                    key={label}
                    variant="ghost"
                    className={destructive ? "text-destructive hover:bg-destructive-soft hover:text-destructive" : undefined}
                    disabled={disabled}
                    aria-description={description}
                    onClick={run}
                  >
                    {label}
                  </Button>
                ))}
              </div>
              <DropdownMenu>
                <DropdownMenuTrigger asChild>
                  <Button
                    variant="ghost"
                    size="icon"
                    aria-label={t("library.moreActions")}
                    disabled={noneSelected}
                    className="@min-[800px]/header:hidden"
                  >
                    <MoreHorizontal className="size-4" />
                  </Button>
                </DropdownMenuTrigger>
                <DropdownMenuContent align="end" className="w-52">
                  {state.categories.length > 0 && (
                    <DropdownMenuSub>
                      <DropdownMenuSubTrigger>{t("library.category")}</DropdownMenuSubTrigger>
                      <DropdownMenuSubContent className="w-52">{selectionCategoryItems}</DropdownMenuSubContent>
                    </DropdownMenuSub>
                  )}
                  {selectionActions.map(({ label, description, disabled, destructive, run }) => (
                    <DropdownMenuItem
                      key={label}
                      variant={destructive ? "destructive" : undefined}
                      disabled={disabled}
                      aria-description={description}
                      onSelect={run}
                    >
                      {label}
                    </DropdownMenuItem>
                  ))}
                </DropdownMenuContent>
              </DropdownMenu>
            </>
          }
        />
      ) : (
        <HeaderBar
          title={
            <h1 className="text-title font-semibold tracking-[-0.015em]">{t("library.title")}</h1>
          }
          search={
            state.library.length > 0 && (
              <SearchPill
                value={query}
                onChange={setQuery}
                placeholder={t("library.searchPlaceholder")}
                className="w-full"
                tourTarget="library-search"
              />
            )
          }
          actions={
            (state.library.length > 0 || canRelock) && (
              <>
                {state.library.length > 0 && (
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
                    <FiltersButton label={t("library.filters")} count={activeFilterCount} labelClassName="max-[1120px]:hidden" />
                  </PopoverTrigger>
                  <PopoverContent align="end" className="w-[340px] p-4">
                    <div className="mb-2 flex items-center justify-between">
                      <span className="text-body font-semibold">{t("library.filters")}</span>
                      <Button variant="ghost" size="sm" disabled={activeFilterCount === 0} onClick={clearFilters}>
                        {t("common.clearFilters")}
                      </Button>
                    </div>
                    <div className="flex flex-col gap-4">
                      <div className="flex flex-wrap gap-1.5">
                        <FilterChip label={t("library.filterUnread")} state={unreadOnly} onClick={() => setUnreadOnly((v) => !v)} />
                        <FilterChip label={t("library.filterDownloaded")} state={downloadedOnly} onClick={() => setDownloadedOnly((v) => !v)} />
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
                          <FilterChip label={t("library.filterNotifications")} state={notify} onClick={() => setNotify(nextTriState)} />
                          <FilterChip label={t("library.filterAutoDownload")} state={autoDownload} onClick={() => setAutoDownload(nextTriState)} />
                          <FilterChip label={t("library.filterAdult")} state={adult} onClick={() => setAdult(nextTriState)} />
                        </div>
                      </FilterSection>

                      <FilterSection
                        title={t("library.yourRating")}
                        hint={ratingRangeActive(ratingMin, ratingMax) ? t("library.unratedHidden") : undefined}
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
                            <FilterChip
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

                      {(librarySources.length > 1 || sourceIds.length > 0) && (
                        <SourceFilter sources={librarySources} selected={sourceIds} setSelection={setSourceSelection} />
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
                  className="max-[900px]:hidden"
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
                )}
                {canRelock && (
                  <IconButton
                    label={hiddenShelves.label}
                    disabled={state.busy}
                    data-hidden-lock="unlocked"
                    onClick={hiddenShelves.toggle}
                    className="bg-accent-soft text-accent hover:bg-accent-soft hover:brightness-110"
                  >
                    <hiddenShelves.Icon />
                  </IconButton>
                )}
              </>
            )
          }
          overflow={
            <DropdownMenu>
              {/* The library tour points its Select and Import steps at this menu; with no books there is nothing to select. */}
              <span data-tour={state.library.length > 0 ? "library-select" : undefined} className="inline-flex">
                <DropdownMenuTrigger asChild>
                  <Button variant="ghost" size="icon" aria-label={t("library.moreActions")} data-tour="library-import">
                    <MoreHorizontal className="size-4" />
                  </Button>
                </DropdownMenuTrigger>
              </span>
              <DropdownMenuContent align="end" className="w-60">
                <DropdownMenuItem disabled={state.busy} onSelect={() => void chooseBook()}>
                  {t("library.import")}
                </DropdownMenuItem>
                {hiddenShelves.available && !state.hiddenShelvesUnlocked && (
                  <DropdownMenuItem disabled={state.busy} onSelect={hiddenShelves.toggle}>
                    {hiddenShelves.label}
                  </DropdownMenuItem>
                )}
                {state.library.length > 0 && (
                  <>
                    <DropdownMenuItem onSelect={() => setSelectMode(true)}>
                      {t("library.selectMultiple")}
                    </DropdownMenuItem>
                    {/* Stands in for the header's grid/list switch, which a narrow window has no room for. */}
                    <DropdownMenuItem
                      className="min-[900px]:hidden"
                      onSelect={() => setViewMode(viewMode === "GRID" ? "LIST" : "GRID")}
                    >
                      {t(viewMode === "GRID" ? "library.switchToList" : "library.switchToGrid")}
                    </DropdownMenuItem>
                    <DropdownMenuItem onSelect={() => setShowStatsModal(true)}>
                      {t("library.statistics")}
                    </DropdownMenuItem>
                  </>
                )}
                {state.library.length > 0 && (
                  <>
                    <DropdownMenuSeparator />
                    <DropdownMenuSub>
                      <DropdownMenuSubTrigger>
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
        <div className={wideToolbar}>
          <ScrollStrip active={activeCategory}>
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
                hidden={typeof tab === "number" && hiddenCategories.has(tab)}
                active={activeCategory === tab}
                onClick={() => setActiveCategory(tab)}
              />
            ))}
          </ScrollStrip>
          <Button
            variant="ghost"
            data-tour="library-categories"
            onClick={() => setShowCategoriesModal(true)}
          >
            {t("library.manageCategories")}
          </Button>
        </div>
      )}

      {preview && (
        <ConfirmDialog title={t(preview.inLibrary ? "library.alreadyAdded" : "chapterList.importBook")}
          message={`${preview.title}${preview.author ? ` ${t("library.byAuthor", { author: preview.author })}` : ""} (${t("common.chapterCount", { count: preview.chapterCount })})${preview.inLibrary ? `\n${t("library.progressKept")}` : ""}`}
          confirmLabel={t(preview.inLibrary ? "bookLocker.openFile" : "library.addToLibrary")} tone="accent"
          onCancel={() => void rpc("cancelBookImport")}
          onConfirm={() => void rpc("confirmBookImport")} />
      )}

      {/* Main Content */}
      <div
        ref={scrollRef}
        className={cn(pageScroll, "px-6 pb-10", state.library.length > 0 ? "pt-2" : "pt-4")}
      >
        {state.library.length === 0 ? (
          <EmptyState
            icon={Library}
            title={t("library.emptyTitle")}
            subtitle={t("library.emptyHint")}
            actionLabel={t("library.browseSources")}
            onAction={() => rpc("showBrowse")}
            secondary={{ label: t("chapterList.importBook"), onAction: () => void chooseBook() }}
          />
        ) : filtered.length === 0 ? (
          <EmptyState
            icon={SearchX}
            title={t("library.noMatches")}
            actionLabel={t("library.resetView")}
            onAction={() => {
              setQuery("");
              setActiveCategory("ALL");
              clearFilters();
            }}
          />
        ) : (
          <LibraryRows
            scroller={scroller}
            books={filtered}
            minCardWidth={viewMode === "GRID" ? CARD_SIZE_MIN_PX[desktopPrefs.cardSize].px : null}
          >
            {(book) => {
              const key = bookKey(book);
              const isSelected = selectMode && selectedBookKeys.has(key);
              return viewMode === "GRID" ? (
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
              ) : (
                <LibraryListRow
                  key={key}
                  book={book}
                  prefs={desktopPrefs}
                  formats={formats}
                  imageUrl={coverUrl(coverBaseUrl, book.novel.thumbnailUrl)}
                  format={formatBadge(book)}
                  cloudOnly={cloudOnly(book)}
                  selectable={selectMode}
                  selected={isSelected}
                  onClick={() => (selectMode ? toggleBookSelected(book) : openBook(book))}
                  onContextMenu={(e) => {
                    e.preventDefault();
                    setContextMenu({ x: e.clientX, y: e.clientY, book });
                  }}
                />
              );
            }}
          </LibraryRows>
        )}
      </div>

      <PointerMenu at={contextMenu} onClose={() => setContextMenu(null)}>
        {contextMenu && (
          <>
            <DropdownMenuItem onSelect={() => void resumeBook(contextMenu.book)}>
              {t("library.resumeReading")}
            </DropdownMenuItem>
            <DropdownMenuItem onSelect={() => void openBook(contextMenu.book)}>{t("library.openDetails")}</DropdownMenuItem>
            {state.categories.length > 0 && (
              <DropdownMenuSub>
                <DropdownMenuSubTrigger>{t("library.category")}</DropdownMenuSubTrigger>
                <DropdownMenuSubContent>
                  <DropdownMenuRadioGroup
                    value={String(contextMenu.book.categoryId ?? "")}
                    onValueChange={(id) =>
                      void rpc("setBookCategory", {
                        sourceId: contextMenu.book.sourceId,
                        novelUrl: contextMenu.book.novelUrl,
                        categoryId: id === "" ? null : Number(id),
                      })
                    }
                  >
                    <DropdownMenuRadioItem value="">{t("library.uncategorized")}</DropdownMenuRadioItem>
                    {state.categories.map((c) => (
                      <DropdownMenuRadioItem key={c.id} value={String(c.id)}>
                        <span className="truncate">{c.name}</span>
                      </DropdownMenuRadioItem>
                    ))}
                  </DropdownMenuRadioGroup>
                </DropdownMenuSubContent>
              </DropdownMenuSub>
            )}
            <DropdownMenuSeparator />
            <DropdownMenuItem variant="destructive" onSelect={() => removal.remove([removalBook(contextMenu.book)])}>
              {t("library.removeFromLibrary")}
            </DropdownMenuItem>
          </>
        )}
      </PointerMenu>

      {/* Deleting asks in its own dialog; this one returns after it, so they never stack. */}
      {showCategoriesModal && !confirmDeleteCat && (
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
          <div className="flex flex-col gap-3">
            {shelfPinPrompt ? (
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
              >
                <div className="text-body font-medium text-foreground">
                  {shelfPinPrompt.create
                    ? t("library.setPinToHide", { name: shelfPinPrompt.catName })
                    : shelfPinPrompt.targetHidden
                      ? t("library.enterPinToHide", { name: shelfPinPrompt.catName })
                      : t("library.enterPinToUnhide", { name: shelfPinPrompt.catName })}
                </div>
                {shelfPinPrompt.create && (
                  <PinRecoveryHint
                    cloudRecovery={canRecoverPinInCloud(state.cloud, state.hiddenShelfPinSynced, "create")}
                    mode="create"
                  />
                )}
                <div className="mt-3 flex flex-col gap-2">
                  <input
                    type="password"
                    inputMode="numeric"
                    autoFocus
                    aria-label={t("library.pinAria")}
                    value={shelfPinInput}
                    onChange={(e) => setShelfPinInput(e.target.value.replace(/\D/g, "").slice(0, shelfPinPrompt.create ? 8 : 12))}
                    placeholder={shelfPinPrompt.create ? t("library.pinPlaceholder") : t("hidden.pin")}
                    className={cn(textField, "w-full")}
                  />
                  {shelfPinPrompt.create && (
                    <input
                      type="password"
                      inputMode="numeric"
                      aria-label={t("library.confirmPinAria")}
                      value={shelfPinConfirm}
                      onChange={(e) => setShelfPinConfirm(e.target.value.replace(/\D/g, "").slice(0, 8))}
                      placeholder={t("library.confirmPin")}
                      className={cn(textField, "w-full")}
                    />
                  )}
                  {!shelfPinPrompt.create && (
                    <PinRecoveryHint
                      cloudRecovery={canRecoverPinInCloud(state.cloud, state.hiddenShelfPinSynced, "unlock")}
                      mode="unlock"
                    />
                  )}
                  <div className="mt-2 flex items-center justify-end gap-2">
                    <Button
                      variant="ghost"
                      onClick={() => {
                        setShelfPinPrompt(null);
                        setShelfPinInput("");
                        setShelfPinConfirm("");
                      }}
                    >
                      {t("common.cancel")}
                    </Button>
                    <Button
                      type="submit"
                      variant="primary"
                      disabled={
                        state.busy ||
                        shelfPinInput.length < 4 ||
                        (shelfPinPrompt.create && shelfPinConfirm.length < 4)
                      }
                    >
                      {shelfPinPrompt.create ? t("library.setPinHide") : t("library.unlock")}
                    </Button>
                  </div>
                </div>
              </form>
            ) : (
            <>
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
                className={cn(textField, "w-full min-w-0 flex-1")}
              />
              <Button type="submit" variant="primary" disabled={!newCategoryName.trim()}>
                {t("library.add")}
              </Button>
            </form>

            {state.categories.length > 0 && (
              <div className="-mx-2 flex flex-col">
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
                    <div key={cat.id} className="flex min-h-9 items-center gap-2 rounded-control ps-2 hover:bg-highlight">
                      {editingCatId === cat.id ? (
                        <form
                          className="flex flex-1 gap-2 pe-2"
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
                            aria-label={t("library.renameNamed", { name: cat.name })}
                            value={editingCatName}
                            onChange={(e) => setEditingCatName(e.target.value)}
                            onKeyDown={(e) => {
                              // The first Escape gives up the new name, not the whole dialog.
                              if (e.key !== "Escape") return;
                              e.stopPropagation();
                              setEditingCatId(null);
                            }}
                            className={cn(textField, "w-full min-w-0 flex-1")}
                          />
                          <Button type="submit">{t("common.save")}</Button>
                        </form>
                      ) : (
                        <>
                          <span dir="auto" title={cat.name} className="min-w-0 truncate text-body">{cat.name}</span>
                          {cat.isDefault && <Badge>{t("library.default")}</Badge>}
                          {cat.isHidden && <Badge>{t("library.hidden")}</Badge>}
                          <DropdownMenu>
                            <DropdownMenuTrigger asChild>
                              <Button
                                variant="ghost"
                                size="icon"
                                className="ms-auto"
                                aria-label={t("common.actionsFor", { name: cat.name })}
                              >
                                <MoreHorizontal className="size-4" />
                              </Button>
                            </DropdownMenuTrigger>
                            <DropdownMenuContent align="end" className="w-52">
                              <DropdownMenuItem
                                inset
                                onSelect={() => {
                                  setEditingCatId(cat.id);
                                  setEditingCatName(cat.name);
                                }}
                              >
                                {t("library.rename")}
                              </DropdownMenuItem>
                              <DropdownMenuItem inset disabled={idx === 0} onSelect={() => moveCat(-1)}>
                                {t("library.moveUp")}
                              </DropdownMenuItem>
                              <DropdownMenuItem
                                inset
                                disabled={idx === state.categories.length - 1}
                                onSelect={() => moveCat(1)}
                              >
                                {t("library.moveDown")}
                              </DropdownMenuItem>
                              <DropdownMenuSeparator />
                              {!cat.isHidden && (
                                <DropdownMenuCheckboxItem
                                  checked={cat.isDefault}
                                  onCheckedChange={(on) =>
                                    void rpc("setDefaultCategory", { id: on ? cat.id : null }).catch(() => {})
                                  }
                                >
                                  {t("library.default")}
                                </DropdownMenuCheckboxItem>
                              )}
                              <DropdownMenuCheckboxItem
                                checked={cat.isHidden}
                                onCheckedChange={(hidden) => {
                                  if (state.hiddenShelfPinConfigured && state.hiddenShelvesUnlocked) {
                                    void rpc("setCategoryHidden", { id: cat.id, hidden }).catch(() => {});
                                    return;
                                  }
                                  setShelfPinInput("");
                                  setShelfPinConfirm("");
                                  setShelfPinPrompt({
                                    catId: cat.id,
                                    catName: cat.name,
                                    targetHidden: hidden,
                                    create: !state.hiddenShelfPinConfigured,
                                  });
                                }}
                              >
                                {t("library.hidden")}
                              </DropdownMenuCheckboxItem>
                              <DropdownMenuSeparator />
                              <DropdownMenuItem
                                inset
                                variant="destructive"
                                onSelect={() => setConfirmDeleteCat({ id: cat.id, name: cat.name, isHidden: cat.isHidden })}
                              >
                                {t("common.delete")}
                              </DropdownMenuItem>
                            </DropdownMenuContent>
                          </DropdownMenu>
                        </>
                      )}
                    </div>
                  );
                })}
              </div>
            )}
            </>
            )}
          </div>
        </ModalDialog>
      )}

      {removal.dialog}

      {confirmDeleteCat && (
        <ConfirmDialog
          title={t("library.deleteCategoryTitle", { name: confirmDeleteCat.name })}
          message={t(
            !confirmDeleteCat.isHidden
              ? "library.deleteCategoryMessage"
              : state.cloud?.email
                ? "library.deleteHiddenCategoryMessage"
                : "library.deleteHiddenCategoryMessageLocal",
          )}
          confirmLabel={t("common.delete")}
          onCancel={() => setConfirmDeleteCat(null)}
          onConfirm={() => {
            const target = confirmDeleteCat;
            setConfirmDeleteCat(null);
            void rpc("deleteCategory", { id: target.id }).catch(() => {});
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
        <div className="pointer-events-none fixed inset-4 z-50 flex items-center justify-center rounded-dialog border-2 border-dashed border-accent bg-background/90 text-title font-semibold animate-modal-enter">
          {t("library.dropTitle")}
        </div>
      )}
    </div>
  );
}

function LibraryRows({
  scroller, books, minCardWidth, children,
}: {
  scroller: HTMLElement | null;
  books: SavedBook[];
  minCardWidth: number | null;
  children: (book: SavedBook) => ReactNode;
}) {
  const container = useRef<HTMLDivElement>(null);
  const [width, setWidth] = useState<number | null>(null);
  const [focus, setFocus] = useState<{ book: number; button: number } | null>(null);
  useLayoutEffect(() => {
    const node = container.current!;
    let previousWidth = node.getBoundingClientRect().width;
    setWidth(previousWidth);
    const observer = new ResizeObserver(([entry]) => {
      // Measuring newly visible rows can change the total height during ordinary scrolling.
      if (entry.contentRect.width === previousWidth) return;
      const oldColumns = libraryLayout(previousWidth, minCardWidth).columns;
      previousWidth = entry.contentRect.width;
      setWidth(previousWidth);
      if (libraryLayout(previousWidth, minCardWidth).columns === oldColumns) return;
      // Reflow can move the focused book into a different, currently unmounted row.
      // Remember which of its buttons had focus before React regroups the cards.
      const active = document.activeElement;
      const row = active?.closest<HTMLElement>("[data-first-book]");
      if (active && row && node.contains(row)) {
        const column = Array.from(row.children).findIndex((card) => card.contains(active));
        const button = Array.from(row.children[column]?.querySelectorAll("button") ?? []).findIndex((el) => el === active);
        if (button >= 0) setFocus({ book: Number(row.dataset.firstBook) + column, button });
      }
    });
    observer.observe(node);
    return () => observer.disconnect();
  }, [minCardWidth]);

  const grid = minCardWidth !== null;
  const { columns, height } = libraryLayout(width ?? 960, minCardWidth);
  const rows = useMemo(() => libraryRows(books, columns).map((items) => ({
    key: `${columns}:${bookKey(items[0])}`, items, height,
  })), [books, columns, height]);

  // Wait for the real column width before restoring measured grid rows.
  if (grid && width === null && typeof window !== "undefined") return <div ref={container} />;

  return (
    <div ref={container}>
      <VirtualRows
        scroller={scroller}
        rows={rows}
        cacheKey="library"
        layout={grid ? width : null}
        focusRow={grid && focus ? Math.floor(focus.book / columns) : undefined}
        gap={grid ? GRID_GAP : 0}
        overscan={grid ? 3 : 8}
      >
        {({ items }, index) => grid ? (
          <div
            className="grid"
            data-first-book={index * columns}
            ref={focus && index === Math.floor(focus.book / columns) ? (row) => {
              if (!row) return;
              const card = row.children[focus.book % columns];
              const button = card?.querySelectorAll("button")[focus.button];
              if (document.activeElement === document.body) button?.focus({ preventScroll: true });
              setFocus(null);
            } : undefined}
            style={{ gridTemplateColumns: `repeat(${columns}, minmax(0, 1fr))`, columnGap: COLUMN_GAP }}
          >
            {items.map(children)}
          </div>
        ) : (
          <div className={cn("@container/list -mx-3 flex flex-col", index < rows.length - 1 && "border-b border-border/60")}>
            {children(items[0])}
          </div>
        )}
      </VirtualRows>
    </div>
  );
}

/**
 * One book as a list row. Every stat has a fixed-width column that stays in place when it is empty, so the same
 * fact lines up in every row. A narrow list drops whole columns, to leave the title room.
 */
function LibraryListRow({
  book,
  prefs,
  formats: { number, percent },
  imageUrl,
  format,
  cloudOnly,
  selectable,
  selected,
  onClick,
  onContextMenu,
}: {
  book: SavedBook;
  prefs: DesktopPrefs;
  formats: Record<"number" | "percent", (value: number) => string>;
  imageUrl: string | null;
  format: "EPUB" | "TXT" | null;
  cloudOnly: boolean | "downloading";
  selectable: boolean;
  selected: boolean;
  onClick: () => void;
  onContextMenu: (e: MouseEvent) => void;
}) {
  const { t } = useI18n();
  const progress = progressOf(book, prefs.includeLockedInTotals);
  const unread = unreadOf(book, prefs.includeLockedInTotals);
  return (
    <button
      type="button"
      aria-pressed={selectable ? selected : undefined}
      onClick={onClick}
      onContextMenu={onContextMenu}
      className={cn(
        "group/row relative flex cursor-default items-center gap-x-3 px-3 py-2 text-start transition-colors focus-visible:-outline-offset-2",
        selected ? "bg-accent-soft" : "hover:bg-highlight",
      )}
    >
      {selectable &&
        (selected ? (
          <CheckSquare className="size-4 shrink-0 text-accent" />
        ) : (
          <Square className="size-4 shrink-0 text-faint" />
        ))}
      <span className="h-14 w-10 shrink-0 overflow-hidden rounded-control bg-surface">
        <CoverImage src={imageUrl} alt="" iconClassName="h-4 w-4 opacity-40" />
      </span>
      <span className="min-w-0 flex-1">
        <span dir="auto" className="block truncate text-body font-medium text-foreground" title={book.novel.title}>
          {book.novel.title}
        </span>
        <span className="flex items-center gap-3 text-meta text-muted-foreground tabular-nums">
          {book.novel.author && <span dir="auto" className="truncate">{book.novel.author}</span>}
          {format && <span className="shrink-0 text-faint">{format}</span>}
          {cloudOnly && <Badge>{t(cloudOnly === "downloading" ? "bookLocker.badgeDownloading" : "bookLocker.badge")}</Badge>}
          {prefs.showLockedBadge && book.lockedCount > 0 && (
            <ListFact icon={Lock} label={t("detail.filterLocked")} value={number(book.lockedCount)} className="text-gold" />
          )}
        </span>
      </span>

      <span className="flex shrink-0 items-center gap-x-6 text-meta text-muted-foreground tabular-nums @max-[720px]/list:gap-x-4">
        {prefs.showRatingBadge && (
          <span className="flex w-10 justify-end @max-[560px]/list:hidden">
            {book.userRating ? (
              <ListFact icon={Star} label={t("library.yourRating")} value={number(book.userRating)} className="fill-current text-gold" />
            ) : null}
          </span>
        )}
        {prefs.showDownloadedBadge && (
          <span className="flex w-16 justify-end @max-[720px]/list:hidden">
            {book.downloadedCount > 0 && (
              <ListFact icon={Download} label={t("library.filterDownloaded")} value={number(book.downloadedCount)} />
            )}
          </span>
        )}
        <span className="flex gap-x-2 text-end">
          {progress && (
            <span className="sr-only">
              {t("library.readProgress", {
                read: number(progress.read),
                total: number(progress.total),
                percent: progress.percent,
              })}
            </span>
          )}
          <span aria-hidden className="w-26">
            {/* Read comes before total in RTL languages too. */}
            {progress && <bdi dir="ltr">{`${number(progress.read)} / ${number(progress.total)}`}</bdi>}
          </span>
          <span aria-hidden className="w-10 @max-[560px]/list:hidden">
            {progress && percent(progress.percent / 100)}
          </span>
        </span>
        {prefs.showUnreadBadge && (
          <span title={unread > 0 ? t("library.filterUnread") : undefined} className="w-12 text-end font-medium text-accent">
            {unread > 0 && (
              <>
                <span className="sr-only">{t("library.filterUnread")} </span>
                {number(unread)}
              </>
            )}
          </span>
        )}
        {/* A click selects instead of opening while selecting; the space stays, so nothing moves. */}
        <ChevronRight
          aria-hidden
          className={cn(
            "size-4 text-faint opacity-60 transition group-hover/row:text-foreground group-hover/row:opacity-100 rtl:-scale-x-100",
            selectable && "invisible",
          )}
        />
      </span>
    </button>
  );
}

/** A count with the icon that says what it counts. */
function ListFact({ icon: Icon, label, value, className }: { icon: typeof Star; label: string; value: string; className?: string }) {
  return (
    <span className="flex shrink-0 items-center gap-1">
      <Icon role="img" aria-label={label} className={cn("size-3 shrink-0", className)} />
      {value}
    </span>
  );
}

function CategoryTab({
  label,
  count,
  hidden = false,
  active,
  onClick,
}: {
  label: string;
  count: number;
  hidden?: boolean;
  active: boolean;
  onClick: () => void;
}) {
  return (
    <button
      type="button"
      aria-pressed={active}
      onClick={onClick}
      className="inline-flex h-8 shrink-0 cursor-default items-center gap-1.5 rounded-control px-3 text-meta font-medium text-muted-foreground transition-colors hover:bg-highlight hover:text-foreground aria-pressed:bg-selected aria-pressed:text-foreground"
    >
      {hidden && <EyeOff aria-hidden className="size-3 shrink-0 text-faint" />}
      <span dir="auto">{label}</span>
      <span className="text-faint tabular-nums">{formatCount(count)}</span>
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

export function SourceFilter({
  sources, selected, setSelection,
}: {
  sources: { id: string; name: string }[];
  selected: string[];
  setSelection: Dispatch<SetStateAction<string[]>>;
}) {
  const { t } = useI18n();
  const [query, setQuery] = useState("");
  const searchable = sources.length > 8;
  const search = searchable ? query.trim().toLowerCase() : "";
  const visible = sources.filter(({ name }) => name.toLowerCase().includes(search));

  return (
    <section className="flex flex-col gap-1.5" aria-label={t("stats.sources")}>
      <div className="flex items-center gap-2 text-meta font-medium">
        {selected.length === 0 ? t("library.allSources") : t("migrate.sourceCount", { count: selected.length })}
        <button
          type="button"
          className="ms-auto text-accent hover:underline disabled:invisible"
          disabled={!selected.length}
          onClick={() => {
            setSelection([]);
            setQuery("");
          }}
        >
          {t("common.clear")}
        </button>
      </div>
      {searchable && <SearchPill value={query} onChange={setQuery} placeholder={t("library.filterSourceName")} />}
      <div className="max-h-32 overflow-y-auto">
        {visible.map(({ id, name }) => (
          <label key={id} className="flex h-8 items-center gap-2 rounded-control px-2 text-body hover:bg-highlight">
            <Checkbox
              checked={selected.includes(id)}
              onCheckedChange={(checked) => {
                // This checkbox changes one saved ID, including when other choices are temporarily hidden.
                setSelection((saved) => checked ? [...saved, id] : saved.filter((value) => value !== id));
              }}
            />
            <span className="truncate" title={name}>{name}</span>
          </label>
        ))}
        {visible.length === 0 && <p className="py-2 text-meta text-muted-foreground">{t("browse.noResults")}</p>}
      </div>
    </section>
  );
}

/** A titled block inside the filter popover. */
function FilterSection({ title, hint, children }: { title: string; hint?: string; children: ReactNode }) {
  return (
    <section className="flex flex-col gap-2">
      <div className="flex items-center gap-1 text-meta font-medium text-foreground">
        {title}
        {hint && <InfoTip text={hint} />}
      </div>
      {children}
    </section>
  );
}
