import { useMemo, useState, type ReactNode } from "react";
import { ChevronDown, Compass, History, MoreHorizontal, SearchX } from "lucide-react";
import type { HistoryEntry, ReaderState } from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { HeaderBar } from "../components/HeaderBar";
import { SearchPill } from "../components/SearchPill";
import { EmptyState } from "../components/EmptyState";
import { ConfirmDialog } from "../components/ConfirmDialog";
import { ChapterName } from "../components/ChapterName";
import { CoverThumb } from "../components/CoverThumb";
import { PageToolbar } from "../components/PageToolbar";
import { pageColumn, pageScroll } from "../components/page";
import { ToggleSwitch } from "../components/ToggleSwitch";
import { VirtualRows } from "./VirtualRows";
import { useScrollContainer } from "../utils/scrollMemory";
import { historyRows } from "../utils/virtualRows";
import { createDayLabel } from "../utils/timeLabels";
import { useI18n } from "../i18n";
import { Button } from "@/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { cn } from "@/lib/utils";
import { Tabs, TabsContent, TabsList, TabsTrigger } from "@/components/ui/tabs";
import { browsingKey, removeBrowsingEntries, useBrowsingHistory, visibleBrowsingEntries, type BrowsingEntry } from "../utils/browsingHistory";

type HistoryTab = "READING" | "BROWSING";
const HISTORY_TAB_KEY = "grimoire.history-tab";

function readHistoryTab(): HistoryTab {
  try {
    return localStorage.getItem(HISTORY_TAB_KEY) === "BROWSING" ? "BROWSING" : "READING";
  } catch {
    return "READING";
  }
}

/** Today, Yesterday, then dates, newest first as the input already is. */
function groupByDay<T>(items: readonly T[], at: (item: T) => number, lang: string): [string, T[]][] {
  const labelFor = createDayLabel(lang);
  const byLabel = new Map<string, T[]>();
  for (const item of items) {
    const label = labelFor(at(item));
    const list = byLabel.get(label) ?? [];
    list.push(item);
    byLabel.set(label, list);
  }
  return Array.from(byLabel.entries());
}

export function HistoryView({
  state,
  coverBaseUrl,
}: {
  state: ReaderState;
  coverBaseUrl: string | null;
}) {
  const { t, lang } = useI18n();
  const [query, setQuery] = useState("");
  const [collapsedDays, setCollapsedDays] = useState<Set<string>>(() => new Set());
  const [confirmClear, setConfirmClear] = useState(false);
  const [tab, setTab] = useState<HistoryTab>(readHistoryTab);
  const { scrollRef, scroller } = useScrollContainer(`history:${tab}`);
  const [browsing, updateBrowsing] = useBrowsingHistory();
  const selectTab = (next: HistoryTab) => {
    setTab(next);
    setQuery("");
    try {
      localStorage.setItem(HISTORY_TAB_KEY, next);
    } catch {
      // The tab still switches for this session.
    }
  };

  // Library novels leave browsing history (Android drops them when added), even if added elsewhere.
  const libraryKeys = useMemo(
    () => new Set(state.library.filter((b) => b.favorite).map((b) => `${b.sourceId}:${b.novelUrl}`)),
    [state.library],
  );
  const visibleBrowsing = useMemo(
    () => visibleBrowsingEntries(browsing, libraryKeys, new Set(state.lockedNovels)),
    [browsing, libraryKeys, state.lockedNovels],
  );
  const browsingGroups = useMemo(() => {
    const q = query.trim().toLowerCase();
    const list = q ? visibleBrowsing.filter((e) => e.title.toLowerCase().includes(q)) : visibleBrowsing;
    return groupByDay(list, (e) => e.openedAt, lang);
  }, [visibleBrowsing, query, lang]);
  const sourceNames = useMemo(() => new Map(state.sources.map((s) => [s.sourceId, s.name])), [state.sources]);

  const coverByNovel = useMemo(() => {
    const map = new Map<string, string | null>();
    for (const b of state.library) {
      map.set(`${b.sourceId}:${b.novelUrl}`, b.novel.thumbnailUrl);
    }
    return map;
  }, [state.library]);

  const filteredHistory = useMemo(() => {
    const q = query.trim().toLowerCase();
    if (!q) return state.history;
    return state.history.filter(
      (e) =>
        e.novelTitle.toLowerCase().includes(q) ||
        e.chapterTitle.toLowerCase().includes(q),
    );
  }, [state.history, query]);

  const groups = useMemo(
    () => groupByDay<HistoryEntry>(filteredHistory, (e) => e.openedAtMillis, lang),
    [filteredHistory, lang],
  );

  const incognitoHint = state.historyRecording ? t("nav.incognitoOffTooltip") : t("nav.incognitoOnTooltip");
  const hasItems = (tab === "READING" ? state.history.length : visibleBrowsing.length) > 0;

  const toggleDay = (day: string) => {
    setCollapsedDays((prev) => {
      const next = new Set(prev);
      if (next.has(day)) next.delete(day);
      else next.add(day);
      return next;
    });
  };

  return (
    <div className="flex h-full flex-col">
      <HeaderBar
        title={
          <h1 className="text-title font-semibold tracking-[-0.015em]">
            {t("history.title")}
          </h1>
        }
        search={
          hasItems ? (
            <SearchPill
              value={query}
              onChange={setQuery}
              placeholder={t("history.searchPlaceholder")}
              ariaLabel={tab === "READING" ? t("history.searchReading") : t("history.searchBrowsing")}
              className="w-full"
            />
          ) : undefined
        }
        actions={
          <label title={incognitoHint} className="flex h-8 cursor-default items-center gap-2 rounded-control px-2 text-meta text-muted-foreground">
            {t("history.recordShort")}
            <ToggleSwitch
              label={t("history.record")}
              description={incognitoHint}
              checked={state.historyRecording}
              onChange={(checked) => void rpc("setHistoryRecording", { enabled: checked }).catch(() => {})}
            />
          </label>
        }
        overflow={
          hasItems ? (
            <DropdownMenu>
              <DropdownMenuTrigger asChild>
                <Button variant="ghost" size="icon" aria-label={t("history.moreActions")}>
                  <MoreHorizontal className="size-4" />
                </Button>
              </DropdownMenuTrigger>
              <DropdownMenuContent align="end" className="min-w-[180px]">
                <DropdownMenuItem variant="destructive" onSelect={() => setConfirmClear(true)}>
                  {t("history.clearAll")}
                </DropdownMenuItem>
              </DropdownMenuContent>
            </DropdownMenu>
          ) : undefined
        }
      />

      <Tabs value={tab} onValueChange={(v) => selectTab(v as HistoryTab)} className="min-h-0 flex-1 gap-0">
        <PageToolbar>
          <TabsList aria-label={t("history.tabs")}>
            <TabsTrigger value="READING">{t("history.reading")}</TabsTrigger>
            <TabsTrigger value="BROWSING">{t("history.browsing")}</TabsTrigger>
          </TabsList>
        </PageToolbar>

        <TabsContent
          value={tab}
          key={tab}
          forceMount
          ref={scrollRef}
          className={pageScroll}
        >
          <div className={pageColumn}>
            {tab === "BROWSING" ? (
              <BrowsingHistoryList
                scroller={scroller}
                entries={visibleBrowsing}
                groups={browsingGroups}
                coverBaseUrl={coverBaseUrl}
                sourceNames={sourceNames}
                knownSourceNames={state.knownSourceNames}
                collapsedDays={collapsedDays}
                onToggleDay={toggleDay}
                onClearQuery={() => setQuery("")}
                onRemove={(entry) => updateBrowsing((list) => removeBrowsingEntries(list, new Set([browsingKey(entry)])))}
              />
            ) : state.history.length === 0 ? (
              <EmptyState
                icon={History}
                title={t("history.readingEmpty")}
                subtitle={state.historyRecording ? t("history.readingEmptyHint") : undefined}
              />
            ) : groups.length === 0 ? (
              <EmptyState
                icon={SearchX}
                title={t("history.noMatches")}
                actionLabel={t("common.clearSearch")}
                onAction={() => setQuery("")}
              />
            ) : (
              <DayGroups scroller={scroller} entryKey={readingKey} groups={groups} collapsedDays={collapsedDays} onToggleDay={toggleDay}>
                {(entry) => (
                  <HistoryRow
                    key={entry.id}
                    cover={coverUrl(coverBaseUrl, coverByNovel.get(`${entry.sourceId}:${entry.novelUrl}`) ?? null)}
                    title={entry.novelTitle}
                    detail={<ChapterName name={entry.chapterTitle} number={entry.chapterNumber} />}
                    at={entry.openedAtMillis}
                    onOpen={() => void rpc("readHistory", { id: entry.id })}
                  >
                    <DropdownMenuItem onSelect={() => void rpc("openHistoryBook", { id: entry.id })}>
                      {t("history.openDetails")}
                    </DropdownMenuItem>
                    <DropdownMenuItem onSelect={() => void rpc("removeHistory", { id: entry.id })}>
                      {t("history.removeEntry")}
                    </DropdownMenuItem>
                  </HistoryRow>
                )}
              </DayGroups>
            )}
          </div>
        </TabsContent>
      </Tabs>

      {confirmClear && tab === "READING" && (
        <ConfirmDialog
          title={t("history.clearReadingTitle")}
          message={t("history.clearReadingMessage")}
          confirmLabel={t("common.clear")}
          onCancel={() => setConfirmClear(false)}
          onConfirm={() => {
            setConfirmClear(false);
            void rpc("clearHistory").catch(() => {});
          }}
        />
      )}
      {confirmClear && tab === "BROWSING" && (
        <ConfirmDialog
          title={t("history.clearBrowsingTitle")}
          message={t("history.clearBrowsingMessage")}
          confirmLabel={t("common.clear")}
          onCancel={() => setConfirmClear(false)}
          onConfirm={() => {
            setConfirmClear(false);
            // As with reading history, novels on a locked hidden shelf are not shown, so they are not cleared.
            updateBrowsing((list) => removeBrowsingEntries(list, new Set(visibleBrowsing.map(browsingKey))));
          }}
        />
      )}
    </div>
  );
}

function BrowsingHistoryList({
  scroller,
  entries,
  groups,
  coverBaseUrl,
  sourceNames,
  knownSourceNames,
  collapsedDays,
  onToggleDay,
  onClearQuery,
  onRemove,
}: {
  scroller: HTMLElement | null;
  entries: BrowsingEntry[];
  groups: [string, BrowsingEntry[]][];
  coverBaseUrl: string | null;
  sourceNames: Map<string, string>;
  knownSourceNames?: Record<string, string>;
  collapsedDays: Set<string>;
  onToggleDay: (day: string) => void;
  onClearQuery: () => void;
  onRemove: (entry: BrowsingEntry) => void;
}) {
  const { t } = useI18n();
  if (entries.length === 0) {
    return (
      <EmptyState
        icon={Compass}
        title={t("history.browsingEmpty")}
      />
    );
  }
  if (groups.length === 0) {
    return (
      <EmptyState
        icon={SearchX}
        title={t("history.noMatches")}
        actionLabel={t("common.clearSearch")}
        onAction={onClearQuery}
      />
    );
  }
  return (
    <DayGroups scroller={scroller} entryKey={browsingKey} groups={groups} collapsedDays={collapsedDays} onToggleDay={onToggleDay}>
      {(entry) => (
        <HistoryRow
          key={browsingKey(entry)}
          cover={coverUrl(coverBaseUrl, entry.thumbnailUrl)}
          title={entry.title}
          detail={
            sourceNames.get(entry.sourceId) ??
            (knownSourceNames?.[entry.sourceId]
              ? t("detail.sourceNotInstalled", { source: knownSourceNames[entry.sourceId] })
              : t("history.sourceNotInstalled"))
          }
          at={entry.openedAt}
          onOpen={() =>
            void rpc("openBrowsedNovel", {
              sourceId: entry.sourceId,
              novelUrl: entry.novelUrl,
              title: entry.title,
            }).catch(() => {})
          }
        >
          <DropdownMenuItem onSelect={() => onRemove(entry)}>{t("history.removeEntry")}</DropdownMenuItem>
        </HistoryRow>
      )}
    </DayGroups>
  );
}

const readingKey = (entry: HistoryEntry) => entry.id;

function DayGroups<T>({
  scroller,
  entryKey,
  groups,
  collapsedDays,
  onToggleDay,
  children,
}: {
  scroller: HTMLElement | null;
  entryKey: (entry: T) => string | number;
  groups: [string, T[]][];
  collapsedDays: Set<string>;
  onToggleDay: (day: string) => void;
  children: (entry: T) => ReactNode;
}) {
  const rows = useMemo(() => historyRows(groups, collapsedDays, entryKey), [groups, collapsedDays, entryKey]);
  return (
    <VirtualRows scroller={scroller} rows={rows}>
      {(row, index) => {
        if (row.kind === "entry") return children(row.entry);
        const collapsed = collapsedDays.has(row.day);
        return (
          <h2 className={cn("pb-1", index > 0 && "pt-6")}>
            <button
              type="button"
              aria-expanded={!collapsed}
              onClick={() => onToggleDay(row.day)}
              className="flex cursor-default items-center gap-1.5 text-title font-semibold text-foreground"
            >
              {row.day}
              <ChevronDown className={cn("size-4 text-faint", collapsed && "-rotate-90 rtl:rotate-90")} />
            </button>
          </h2>
        );
      }}
    </VirtualRows>
  );
}

/** One opened chapter or viewed novel; [children] are the items of its menu. */
function HistoryRow({
  cover,
  title,
  detail,
  at,
  onOpen,
  children,
}: {
  cover: string | null;
  title: string;
  detail: ReactNode;
  at: number;
  onOpen: () => void;
  children: ReactNode;
}) {
  const { t, lang } = useI18n();
  return (
    <div className="-mx-3 flex items-center gap-2 rounded-control px-3 transition-colors hover:bg-highlight">
      <button type="button" onClick={onOpen} className="flex min-w-0 flex-1 cursor-default items-center gap-3 py-1.5 text-start">
        <CoverThumb src={cover} />
        <span className="min-w-0 flex-1">
          <span dir="auto" className="block truncate text-body font-medium text-foreground">{title}</span>
          <span className="block truncate text-meta text-muted-foreground">{detail}</span>
        </span>
        <span className="shrink-0 text-meta tabular-nums text-muted-foreground">
          {new Date(at).toLocaleTimeString(lang, { hour: "numeric", minute: "2-digit" })}
        </span>
      </button>
      <DropdownMenu>
        <DropdownMenuTrigger asChild>
          <Button variant="ghost" size="icon-sm" aria-label={t("common.actionsFor", { name: title })}>
            <MoreHorizontal />
          </Button>
        </DropdownMenuTrigger>
        <DropdownMenuContent align="end">{children}</DropdownMenuContent>
      </DropdownMenu>
    </div>
  );
}
