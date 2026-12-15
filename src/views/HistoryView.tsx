import { useMemo, useState } from "react";
import { BookOpen, ChevronDown, ChevronRight, Compass, EyeOff, History, Play, SearchX, Trash2 } from "lucide-react";
import type { HistoryEntry, ReaderState } from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { HeaderBar } from "../components/HeaderBar";
import { SearchPill } from "../components/SearchPill";
import { EmptyState } from "../components/EmptyState";
import { ConfirmDialog } from "../components/ConfirmDialog";
import { CoverImage } from "../components/CoverImage";
import { ToggleSwitch } from "../components/ToggleSwitch";
import { useScrollMemory } from "../utils/scrollMemory";
import { t as translate, useI18n } from "../i18n";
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
  const today = new Date();
  today.setHours(0, 0, 0, 0);
  const yesterday = new Date(today);
  yesterday.setDate(today.getDate() - 1);
  const byLabel = new Map<string, T[]>();
  for (const item of items) {
    const d = new Date(at(item));
    d.setHours(0, 0, 0, 0);
    const label =
      d.getTime() === today.getTime()
        ? translate("common.today")
        : d.getTime() === yesterday.getTime()
          ? translate("common.yesterday")
          : d.toLocaleDateString(lang, { month: "short", day: "numeric", year: "numeric" });
    const list = byLabel.get(label) ?? [];
    list.push(item);
    byLabel.set(label, list);
  }
  return Array.from(byLabel.entries());
}

export { ToggleSwitch };

export function HistoryView({
  state,
  coverBaseUrl,
}: {
  state: ReaderState;
  coverBaseUrl: string | null;
}) {
  const { t, lang } = useI18n();
  const scrollRef = useScrollMemory("history");
  const [query, setQuery] = useState("");
  const [collapsedDays, setCollapsedDays] = useState<Set<string>>(() => new Set());
  const [confirmClear, setConfirmClear] = useState(false);
  const [tab, setTab] = useState<HistoryTab>(readHistoryTab);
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
        left={
          <h1 className="text-[15px] font-semibold tracking-[-0.015em]" data-tauri-drag-region>
            {t("history.title")}
          </h1>
        }
        right={
          <div className="flex items-center gap-2">
            {(tab === "READING" ? state.history.length : visibleBrowsing.length) > 0 && (
              <>
                <SearchPill
                  value={query}
                  onChange={setQuery}
                  placeholder={t("history.searchPlaceholder")}
                  ariaLabel={tab === "READING" ? t("history.searchReading") : t("history.searchBrowsing")}
                  className="w-[210px]"
                />
                <button
                  type="button"
                  onClick={() => setConfirmClear(true)}
                  className="inline-flex h-8 items-center gap-1.5 rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3 text-[12px] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--danger)]"
                >
                  <Trash2 className="h-3.5 w-3.5" />
                  {t("history.clearAll")}
                </button>
              </>
            )}
          </div>
        }
      />

      <div
        role="tablist"
        aria-label={t("history.tabs")}
        className="flex items-center gap-1.5 border-b border-[var(--border-hairline)] px-6 py-2"
      >
        {([
          ["READING", t("history.reading"), state.history.length],
          ["BROWSING", t("history.browsing"), visibleBrowsing.length],
        ] as const).map(([key, label, count]) => (
          <button
            key={key}
            id={`history-tab-${key}`}
            type="button"
            role="tab"
            aria-selected={tab === key}
            aria-controls="history-panel"
            tabIndex={tab === key ? 0 : -1}
            onClick={() => selectTab(key)}
            onKeyDown={(e) => {
              // Two tabs: every arrow, Home and End moves to the other one.
              if (!["ArrowLeft", "ArrowRight", "Home", "End"].includes(e.key)) return;
              e.preventDefault();
              const next = e.key === "Home" ? "READING" : e.key === "End" ? "BROWSING" : key === "READING" ? "BROWSING" : "READING";
              selectTab(next);
              document.getElementById(`history-tab-${next}`)?.focus();
            }}
            className={`inline-flex h-7 shrink-0 items-center gap-1.5 rounded-full px-3 text-[12px] font-medium transition-colors ${
              tab === key
                ? "bg-[var(--accent-soft)] text-[var(--accent)]"
                : "text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
            }`}
          >
            <span>{label}</span>
            <span className="text-[10.5px] opacity-70 tabular-nums">{count}</span>
          </button>
        ))}
      </div>

      <div
        ref={scrollRef}
        id="history-panel"
        role="tabpanel"
        aria-labelledby={`history-tab-${tab}`}
        className="flex-1 overflow-y-auto animate-view-enter"
      >
        <div className="mx-auto max-w-[780px] px-6 py-5">
          {/* Recording / Incognito toggle card */}
          <div
            className={`flex items-center justify-between gap-4 rounded-xl border px-4 py-3.5 transition-colors ${
              state.historyRecording
                ? "border-[var(--border-hairline)] bg-[var(--bg-surface)]/70"
                : "border-[var(--warn)]/35 bg-[var(--warn-soft)]/50"
            }`}
          >
            <div className="flex min-w-0 items-center gap-3">
              {!state.historyRecording && (
                <div className="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-[var(--warn-soft)] text-[var(--warn)]">
                  <EyeOff className="h-4 w-4" />
                </div>
              )}
              <div className="min-w-0">
                <div className="text-[13.5px] font-medium text-[var(--text-primary)]">
                  {state.historyRecording ? t("history.record") : t("history.incognitoActive")}
                </div>
                <div className="text-[12px] text-[var(--text-secondary)]">
                  {state.historyRecording
                    ? t("history.recordHint")
                    : t("history.pausedHint")}
                </div>
              </div>
            </div>
            <ToggleSwitch
              label={t("history.record")}
              checked={state.historyRecording}
              onChange={(checked) => rpc("setHistoryRecording", { enabled: checked })}
            />
          </div>

          {tab === "BROWSING" ? (
            <BrowsingHistoryList
              entries={visibleBrowsing}
              groups={browsingGroups}
              query={query}
              recording={state.historyRecording}
              coverBaseUrl={coverBaseUrl}
              sourceNames={sourceNames}
              collapsedDays={collapsedDays}
              onToggleDay={toggleDay}
              onClearQuery={() => setQuery("")}
              onRemove={(entry) => updateBrowsing((list) => removeBrowsingEntries(list, new Set([browsingKey(entry)])))}
            />
          ) : state.history.length === 0 ? (
            <EmptyState
              icon={History}
              title={t("history.readingEmpty")}
              subtitle={
                state.historyRecording
                  ? t("history.readingEmptyHint")
                  : t("history.readingEmptyPaused")
              }
            />
          ) : groups.length === 0 ? (
            <EmptyState
              icon={SearchX}
              title={t("history.noMatches")}
              subtitle={t("history.noReadingMatches", { query: query.trim() })}
              actionLabel={t("common.clearSearch")}
              onAction={() => setQuery("")}
            />
          ) : (
            <div className="mt-6 flex flex-col gap-5">
              {groups.map(([day, entries]) => {
                const collapsed = collapsedDays.has(day);
                return (
                  <section key={day}>
                    <h2 className="mb-2">
                      <button
                        type="button"
                        aria-expanded={!collapsed}
                        onClick={() => toggleDay(day)}
                        className="flex items-center gap-1.5 text-[11.5px] font-semibold uppercase tracking-wider text-[var(--text-muted)] hover:text-[var(--text-primary)]"
                      >
                        {collapsed ? (
                          <ChevronRight className="h-3.5 w-3.5" />
                        ) : (
                          <ChevronDown className="h-3.5 w-3.5" />
                        )}
                        <span>{day}</span>
                        <span className="tabular-nums opacity-70">({entries.length})</span>
                      </button>
                    </h2>
                    {!collapsed && (
                      <div className="divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/45">
                        {entries.map((entry) => {
                          const rawCover = coverByNovel.get(`${entry.sourceId}:${entry.novelUrl}`) ?? null;
                          const img = coverUrl(coverBaseUrl, rawCover);
                          const time = new Date(entry.openedAtMillis).toLocaleTimeString(lang, {
                            hour: "numeric",
                            minute: "2-digit",
                          });
                          return (
                            <div
                              key={entry.id}
                              className="group flex items-center gap-3.5 px-3.5 py-2.5 transition-colors hover:bg-[var(--row-hover)]"
                            >
                              <div className="h-11 w-8 shrink-0 overflow-hidden rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)]">
                                <CoverImage src={img} alt="" iconClassName="h-3.5 w-3.5 opacity-45" />
                              </div>
                              <button
                                type="button"
                                onClick={() => rpc("readHistory", { id: entry.id })}
                                className="min-w-0 flex-1 text-left"
                              >
                                <div className="truncate text-[13.5px] font-medium text-[var(--text-primary)]">
                                  {entry.novelTitle}
                                </div>
                                <div className="truncate text-[12px] text-[var(--text-secondary)]">
                                  {entry.chapterTitle} · {time}
                                </div>
                              </button>
                              <button
                                type="button"
                                title={t("history.openDetails")}
                                aria-label={t("history.openDetailsNamed", { title: entry.novelTitle })}
                                onClick={() => rpc("openHistoryBook", { id: entry.id })}
                                className="flex h-8 w-8 items-center justify-center rounded-full text-[var(--text-muted)] transition-colors hover:bg-[var(--row-active)] hover:text-[var(--text-primary)]"
                              >
                                <BookOpen className="h-3.5 w-3.5" />
                              </button>
                              <button
                                type="button"
                                title={t("history.resumeChapter")}
                                aria-label={t("history.resumeChapter")}
                                onClick={() => rpc("readHistory", { id: entry.id })}
                                className="flex h-8 w-8 items-center justify-center rounded-full text-[var(--text-secondary)] transition-colors hover:bg-[var(--accent-soft)] hover:text-[var(--accent)]"
                              >
                                <Play className="h-3.5 w-3.5 fill-current" />
                              </button>
                              <button
                                type="button"
                                title={t("history.removeEntry")}
                                aria-label={t("history.removeEntry")}
                                onClick={() => rpc("removeHistory", { id: entry.id })}
                                className="flex h-8 w-8 items-center justify-center rounded-full text-[var(--text-muted)] transition-colors hover:bg-[var(--danger-soft)] hover:text-[var(--danger)]"
                              >
                                <Trash2 className="h-3.5 w-3.5" />
                              </button>
                            </div>
                          );
                        })}
                      </div>
                    )}
                  </section>
                );
              })}
            </div>
          )}
        </div>
      </div>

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
  entries,
  groups,
  query,
  recording,
  coverBaseUrl,
  sourceNames,
  collapsedDays,
  onToggleDay,
  onClearQuery,
  onRemove,
}: {
  entries: BrowsingEntry[];
  groups: [string, BrowsingEntry[]][];
  query: string;
  recording: boolean;
  coverBaseUrl: string | null;
  sourceNames: Map<string, string>;
  collapsedDays: Set<string>;
  onToggleDay: (day: string) => void;
  onClearQuery: () => void;
  onRemove: (entry: BrowsingEntry) => void;
}) {
  const { t, lang } = useI18n();
  if (entries.length === 0) {
    return (
      <EmptyState
        icon={Compass}
        title={t("history.browsingEmpty")}
        subtitle={
          recording
            ? t("history.browsingEmptyHint")
            : t("history.browsingEmptyPaused")
        }
      />
    );
  }
  if (groups.length === 0) {
    return (
      <EmptyState
        icon={SearchX}
        title={t("history.noMatches")}
        subtitle={t("history.noBrowsingMatches", { query: query.trim() })}
        actionLabel={t("common.clearSearch")}
        onAction={onClearQuery}
      />
    );
  }
  return (
    <div className="mt-6 flex flex-col gap-5">
      {groups.map(([day, list]) => {
        const collapsed = collapsedDays.has(day);
        return (
          <section key={day}>
            <h2 className="mb-2">
              <button
                type="button"
                aria-expanded={!collapsed}
                onClick={() => onToggleDay(day)}
                className="flex items-center gap-1.5 text-[11.5px] font-semibold uppercase tracking-wider text-[var(--text-muted)] hover:text-[var(--text-primary)]"
              >
                {collapsed ? <ChevronRight className="h-3.5 w-3.5" /> : <ChevronDown className="h-3.5 w-3.5" />}
                <span>{day}</span>
                <span className="tabular-nums opacity-70">({list.length})</span>
              </button>
            </h2>
            {!collapsed && (
              <div className="divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/45">
                {list.map((entry) => {
                  const time = new Date(entry.openedAt).toLocaleTimeString(lang, {
                    hour: "numeric",
                    minute: "2-digit",
                  });
                  return (
                    <div
                      key={browsingKey(entry)}
                      className="group flex items-center gap-3.5 px-3.5 py-2.5 transition-colors hover:bg-[var(--row-hover)]"
                    >
                      <div className="h-11 w-8 shrink-0 overflow-hidden rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)]">
                        <CoverImage src={coverUrl(coverBaseUrl, entry.thumbnailUrl)} alt="" iconClassName="h-3.5 w-3.5 opacity-45" />
                      </div>
                      <button
                        type="button"
                        onClick={() =>
                          void rpc("openBrowsedNovel", {
                            sourceId: entry.sourceId,
                            novelUrl: entry.novelUrl,
                            title: entry.title,
                          }).catch(() => {})
                        }
                        className="min-w-0 flex-1 text-left"
                      >
                        <div className="truncate text-[13.5px] font-medium text-[var(--text-primary)]">{entry.title}</div>
                        <div className="truncate text-[12px] text-[var(--text-secondary)]">
                          {sourceNames.get(entry.sourceId) ?? t("history.sourceNotInstalled")} · {time}
                        </div>
                      </button>
                      <button
                        type="button"
                        title={t("history.removeBrowsing")}
                        aria-label={t("history.removeBrowsingNamed", { title: entry.title })}

                        onClick={() => onRemove(entry)}
                        className="flex h-8 w-8 items-center justify-center rounded-full text-[var(--text-muted)] transition-colors hover:bg-[var(--danger-soft)] hover:text-[var(--danger)]"
                      >
                        <Trash2 className="h-3.5 w-3.5" />
                      </button>
                    </div>
                  );
                })}
              </div>
            )}
          </section>
        );
      })}
    </div>
  );
}
