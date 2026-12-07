import { useMemo, useState } from "react";
import { BookOpen, ChevronDown, ChevronRight, EyeOff, History, Play, SearchX, Trash2 } from "lucide-react";
import type { HistoryEntry, ReaderState } from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { HeaderBar } from "../components/HeaderBar";
import { SearchPill } from "../components/SearchPill";
import { EmptyState } from "../components/EmptyState";
import { ConfirmDialog } from "../components/ConfirmDialog";
import { CoverImage } from "../components/CoverImage";
import { ToggleSwitch } from "../components/ToggleSwitch";
import { useScrollMemory } from "../utils/scrollMemory";

export { ToggleSwitch };

export function HistoryView({
  state,
  coverBaseUrl,
}: {
  state: ReaderState;
  coverBaseUrl: string | null;
}) {
  const scrollRef = useScrollMemory("history");
  const [query, setQuery] = useState("");
  const [collapsedDays, setCollapsedDays] = useState<Set<string>>(() => new Set());
  const [confirmClear, setConfirmClear] = useState(false);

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

  const groups = useMemo(() => {
    const today = new Date();
    today.setHours(0, 0, 0, 0);
    const yesterday = new Date(today);
    yesterday.setDate(today.getDate() - 1);

    const byLabel = new Map<string, HistoryEntry[]>();
    for (const entry of filteredHistory) {
      const d = new Date(entry.openedAtMillis);
      d.setHours(0, 0, 0, 0);
      let label: string;
      if (d.getTime() === today.getTime()) label = "Today";
      else if (d.getTime() === yesterday.getTime()) label = "Yesterday";
      else label = d.toLocaleDateString(undefined, { month: "short", day: "numeric", year: "numeric" });
      const list = byLabel.get(label) ?? [];
      list.push(entry);
      byLabel.set(label, list);
    }
    return Array.from(byLabel.entries());
  }, [filteredHistory]);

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
            Reading history
          </h1>
        }
        right={
          <div className="flex items-center gap-2">
            {state.history.length > 0 && (
              <>
                <SearchPill
                  value={query}
                  onChange={setQuery}
                  placeholder="Search history…"
                  ariaLabel="Search reading history"
                  className="w-[210px]"
                />
                <button
                  type="button"
                  onClick={() => setConfirmClear(true)}
                  className="inline-flex h-8 items-center gap-1.5 rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3 text-[12px] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--danger)]"
                >
                  <Trash2 className="h-3.5 w-3.5" />
                  Clear all
                </button>
              </>
            )}
          </div>
        }
      />

      <div ref={scrollRef} className="flex-1 overflow-y-auto animate-view-enter">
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
                  {state.historyRecording ? "Record opened chapters" : "Incognito mode active"}
                </div>
                <div className="text-[12px] text-[var(--text-secondary)]">
                  {state.historyRecording
                    ? "Keep a local list of chapters you open."
                    : "History recording is paused. Chapters you open won't be logged."}
                </div>
              </div>
            </div>
            <ToggleSwitch
              label="Record opened chapters"
              checked={state.historyRecording}
              onChange={(checked) => rpc("setHistoryRecording", { enabled: checked })}
            />
          </div>

          {state.history.length === 0 ? (
            <EmptyState
              icon={History}
              title="No reading history yet"
              subtitle={
                state.historyRecording
                  ? "Chapters you open will appear here."
                  : "Turn on recording above to keep track of chapters you open."
              }
            />
          ) : groups.length === 0 ? (
            <EmptyState
              icon={SearchX}
              title="No matching history"
              subtitle={`No opened chapters match "${query.trim()}".`}
              actionLabel="Clear search"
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
                          const time = new Date(entry.openedAtMillis).toLocaleTimeString(undefined, {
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
                                title="Open book details"
                                aria-label={`Open ${entry.novelTitle} details`}
                                onClick={() => rpc("openHistoryBook", { id: entry.id })}
                                className="flex h-8 w-8 items-center justify-center rounded-full text-[var(--text-muted)] transition-colors hover:bg-[var(--row-active)] hover:text-[var(--text-primary)]"
                              >
                                <BookOpen className="h-3.5 w-3.5" />
                              </button>
                              <button
                                type="button"
                                title="Resume chapter"
                                aria-label="Resume chapter"
                                onClick={() => rpc("readHistory", { id: entry.id })}
                                className="flex h-8 w-8 items-center justify-center rounded-full text-[var(--text-secondary)] transition-colors hover:bg-[var(--accent-soft)] hover:text-[var(--accent)]"
                              >
                                <Play className="h-3.5 w-3.5 fill-current" />
                              </button>
                              <button
                                type="button"
                                title="Remove history entry"
                                aria-label="Remove history entry"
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

      {confirmClear && (
        <ConfirmDialog
          title="Clear reading history?"
          message="This removes your opened-chapter log. Saved library books and reading positions stay intact."
          confirmLabel="Clear"
          onCancel={() => setConfirmClear(false)}
          onConfirm={() => {
            setConfirmClear(false);
            void rpc("clearHistory").catch(() => {});
          }}
        />
      )}
    </div>
  );
}
