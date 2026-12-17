import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { useVirtualizer } from "@tanstack/react-virtual";
import {
  BookOpen,
  CheckSquare,
  ChevronDown,
  ChevronsUp,
  CircleAlert,
  CircleCheck,
  Clock,
  Download,
  Gauge,
  Loader2,
  Minus,
  MoreHorizontal,
  Pause,
  Play,
  Plus,
  RotateCcw,
  Trash2,
  X,
} from "lucide-react";
import { coverUrl, rpc } from "../api/client";
import type { DownloadChapterState, ReaderState } from "../api/types";
import { ConfirmDialog } from "../components/ConfirmDialog";
import { CoverImage } from "../components/CoverImage";
import { EmptyState } from "../components/EmptyState";
import { HeaderBar } from "../components/HeaderBar";
import { useI18n } from "../i18n";
import type { MessageKey } from "../i18n/en";
import {
  DOWNLOAD_STATES,
  MAX_CONCURRENCY,
  MIN_CONCURRENCY,
  countByState,
  downloadRows,
  filterDownloads,
  isImported,
  isSelected,
  nextFilter,
  novelKey,
  novelSelection,
  novelsToOpen,
  selectRange,
  selectionTargets,
  summarizeSelection,
  toggleAll,
  toggleChapter,
  toggleNovel,
  type DownloadFilter,
  type DownloadRow,
  type DownloadSelection,
  type DownloadTarget,
  type ShownNovel,
} from "../utils/downloads";
import { useScrollMemory } from "../utils/scrollMemory";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Checkbox } from "@/components/ui/checkbox";
import { controlIndicator } from "@/components/ui/control";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { IconButton } from "@/components/ui/icon-button";
import { Popover, PopoverContent, PopoverTrigger } from "@/components/ui/popover";
import { Separator } from "@/components/ui/separator";
import { ToggleGroup, ToggleGroupItem } from "@/components/ui/toggle-group";
import { cn } from "@/lib/utils";

const STATE_LABELS = {
  DOWNLOADING: "downloads.filterDownloading",
  QUEUED: "queue.filterQueued",
  DOWNLOADED: "downloads.filterDone",
  FAILED: "queue.filterFailed",
} as const satisfies Record<DownloadChapterState, MessageKey>;

const STATE_ICONS = { DOWNLOADING: Download, QUEUED: Clock, DOWNLOADED: CircleCheck, FAILED: CircleAlert };

/** The novel header's tallies, in Android's order. */
const TALLIES = [
  ["DOWNLOADED", "downloads.countDownloaded"],
  ["QUEUED", "queue.queuedCount"],
  ["DOWNLOADING", "downloads.countDownloading"],
  ["FAILED", "queue.failedCount"],
] as const satisfies readonly (readonly [DownloadChapterState, MessageKey])[];

/** Kept while the app runs, so coming back from a chapter finds the list as it was left. */
const remembered: { expanded: ReadonlySet<string>; filter: DownloadFilter } = { expanded: new Set(), filter: new Set() };

const NOTHING: DownloadSelection = new Map();

/** A refused action shows as a toast, which `rpc` raises itself. */
const send = (method: string, params: Record<string, unknown> = {}) => void rpc(method, params).catch(() => {});

export function DownloadsView({ state, coverBaseUrl }: { state: ReaderState; coverBaseUrl: string | null }) {
  const { t } = useI18n();
  const queue = state.downloadQueue;
  const novels = useMemo(() => state.downloads ?? [], [state.downloads]);
  const [filter, setFilter] = useState<DownloadFilter>(remembered.filter);
  const [expanded, setExpanded] = useState<ReadonlySet<string>>(remembered.expanded);
  const [selecting, setSelecting] = useState(false);
  const [selection, setSelection] = useState<DownloadSelection>(NOTHING);
  const rangeStart = useRef<{ novel: string; url: string } | null>(null);
  const [confirmDelete, setConfirmDelete] = useState<{ count: number; targets: DownloadTarget[] } | null>(null);
  const [confirmCancelAll, setConfirmCancelAll] = useState(false);

  useEffect(() => {
    remembered.filter = filter;
    remembered.expanded = expanded;
  }, [filter, expanded]);

  const counts = useMemo(() => countByState(novels), [novels]);
  const shown = useMemo(() => filterDownloads(novels, filter), [novels, filter]);
  const rows = useMemo(() => downloadRows(shown, expanded), [shown, expanded]);
  const summary = useMemo(() => summarizeSelection(selection, shown), [selection, shown]);
  const sources = useMemo(() => new Set(state.sources.map((s) => s.sourceId)), [state.sources]);

  // The engine publishes chapters only for the novels asked for, and forgets them when it restarts.
  const lastOpened = useRef<string | null>(null);
  const opened = novelsToOpen(novels, expanded, selection);
  const openedKey = opened.map(novelKey).sort().join("\n");
  const missing = opened.some((novel) => !novel.chapters);
  useEffect(() => {
    if (lastOpened.current === openedKey && !missing) return;
    lastOpened.current = openedKey;
    send("openDownloadChapters", { books: opened.map(({ sourceId, novelUrl }) => ({ sourceId, novelUrl })) });
    // `opened` is new on every state; its key says when its novels change.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [openedKey, missing]);

  const finishSelection = useCallback(() => {
    setSelecting(false);
    setSelection(NOTHING);
    rangeStart.current = null;
  }, []);

  useEffect(() => {
    if (!selecting) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== "Escape" || document.querySelector('[role="dialog"], [role="alertdialog"], [role="menu"], [role="listbox"]')) return;
      e.preventDefault();
      finishSelection();
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [selecting, finishSelection]);

  // Nothing is left to select once the last download goes.
  useEffect(() => {
    if (novels.length === 0) finishSelection();
  }, [novels.length, finishSelection]);

  const scroller = useRef<HTMLElement | null>(null);
  const remember = useScrollMemory("downloads");
  const scrollRef = useCallback((el: HTMLElement | null) => {
    scroller.current = el;
    remember(el);
  }, [remember]);
  const virtualizer = useVirtualizer({
    count: rows.length,
    getScrollElement: () => scroller.current,
    estimateSize: (index) => (rows[index]?.type === "novel" ? 68 : 40),
    getItemKey: (index) => rows[index]?.id ?? index,
    overscan: 12,
    paddingStart: 8,
    paddingEnd: 24,
  });

  if (!queue) return null;

  const toggleExpanded = (key: string) =>
    setExpanded((prev) => {
      const next = new Set(prev);
      if (!next.delete(key)) next.add(key);
      return next;
    });

  const chooseChapter = (novel: ShownNovel, url: string, range: boolean) => {
    const from = rangeStart.current;
    setSelection((prev) =>
      range && from?.novel === novel.key ? selectRange(prev, novel, from.url, url) : toggleChapter(prev, novel, url),
    );
    rangeStart.current = { novel: novel.key, url };
  };

  /** Runs a bulk action on the selected chapters in [states], then leaves selection, as Android does. */
  const act = (method: string, states: readonly DownloadChapterState[]) => {
    const covered = states.filter((s) => filter.size === 0 || filter.has(s));
    send(method, { targets: selectionTargets(selection, shown, covered), states: covered });
    finishSelection();
  };

  const pending = queue.queued + queue.failed;
  const { DOWNLOADING: downloading, QUEUED: queued, FAILED: failed } = summary.counts;

  return (
    <div className="flex h-full flex-col">
      <HeaderBar
        title={
          <>
            <h1 data-tauri-drag-region className="text-title font-semibold tracking-[-0.015em]">{t("nav.downloads")}</h1>
            {queue.paused ? <Badge variant="warn">{t("queue.paused")}</Badge> : state.offline && <Badge>{t("queue.offline")}</Badge>}
          </>
        }
        actions={
          <>
            {(queue.queued > 0 || queue.paused) && (
              <Button onClick={() => send("pauseDownloads", { paused: !queue.paused })}>
                {queue.paused ? <Play /> : <Pause />}
                {queue.paused ? t("downloads.resume") : t("downloads.pause")}
              </Button>
            )}
            <ParallelDownloads
              value={queue.concurrency ?? MIN_CONCURRENCY}
              onChange={(count) => send("setDownloadConcurrency", { count })}
            />
            {novels.length > 0 && (
              <IconButton
                label={t("detail.selectMultiple")}
                aria-pressed={selecting}
                className={cn(selecting && "bg-accent-soft text-accent hover:bg-accent-soft hover:text-accent")}
                onClick={() => (selecting ? finishSelection() : setSelecting(true))}
              >
                <CheckSquare />
              </IconButton>
            )}
          </>
        }
        overflow={
          pending > 0 && (
            <DropdownMenu>
              <DropdownMenuTrigger asChild>
                <Button variant="ghost" size="icon" aria-label={t("downloads.moreActions")}>
                  <MoreHorizontal className="size-4" />
                </Button>
              </DropdownMenuTrigger>
              <DropdownMenuContent align="end" className="min-w-[200px]">
                <DropdownMenuItem disabled={queue.failed === 0 || state.offline} onSelect={() => send("retryAllFailedDownloads")}>
                  <RotateCcw />
                  {t("queue.retryAllFailed")}
                </DropdownMenuItem>
                <DropdownMenuItem disabled={queue.failed === 0} onSelect={() => send("clearFailedDownloads")}>
                  <X />
                  {t("queue.clearFailed")}
                </DropdownMenuItem>
                <DropdownMenuSeparator />
                <DropdownMenuItem variant="destructive" onSelect={() => setConfirmCancelAll(true)}>
                  <Trash2 />
                  {t("queue.cancelAll")}
                </DropdownMenuItem>
              </DropdownMenuContent>
            </DropdownMenu>
          )
        }
      />

      {novels.length > 0 && (
        <div className="shrink-0 border-b border-border px-6 py-2">
          <div className="mx-auto max-w-[820px]">
            <ToggleGroup
              type="multiple"
              aria-label={t("downloads.filterAria")}
              value={filter.size === 0 ? ["ALL"] : [...filter]}
              onValueChange={(pressed) => {
                setFilter((prev) => nextFilter(prev, pressed));
                // A whole-novel choice covers what the filter shows, so another filter must not widen it.
                setSelection(NOTHING);
                rangeStart.current = null;
              }}
              className="max-w-full"
            >
              <ToggleGroupItem value="ALL">
                {t("common.all")}
                <Count value={DOWNLOAD_STATES.reduce((sum, s) => sum + counts[s], 0)} />
              </ToggleGroupItem>
              {DOWNLOAD_STATES.map((s) => {
                const Icon = STATE_ICONS[s];
                return (
                  <ToggleGroupItem key={s} value={s} disabled={counts[s] === 0 && !filter.has(s)}>
                    <Icon className={cn("max-[900px]:hidden", s === "FAILED" && counts[s] > 0 && "text-destructive")} />
                    {t(STATE_LABELS[s])}
                    <Count value={counts[s]} />
                  </ToggleGroupItem>
                );
              })}
            </ToggleGroup>
          </div>
        </div>
      )}

      <div ref={scrollRef} className="min-h-0 flex-1 overflow-y-auto animate-view-enter">
        <div className="mx-auto h-full max-w-[868px] px-6">
          {novels.length === 0 ? (
            <EmptyState icon={Download} title={t("downloads.empty")} subtitle={t("queue.emptySubtitle")} />
          ) : shown.length === 0 ? (
            <p className="py-16 text-center text-body text-muted-foreground">{t("downloads.noFilterMatches")}</p>
          ) : (
            <div role="list" aria-label={t("nav.downloads")} className="relative" style={{ height: virtualizer.getTotalSize() }}>
              {virtualizer.getVirtualItems().map((item) => {
                const row = rows[item.index];
                return (
                  <div
                    key={item.key}
                    role="listitem"
                    data-index={item.index}
                    ref={virtualizer.measureElement}
                    className="absolute inset-x-0 top-0"
                    style={{ transform: `translateY(${item.start}px)` }}
                  >
                    {row.type === "novel" ? (
                      <NovelRow
                        row={row}
                        first={item.index === 0}
                        coverBaseUrl={coverBaseUrl}
                        selected={selecting ? novelSelection(selection, row.novel) : null}
                        onToggleSelected={() => setSelection((prev) => toggleNovel(prev, row.novel))}
                        onToggleExpanded={() => toggleExpanded(row.novel.key)}
                      />
                    ) : row.type === "loading" ? (
                      <ChildRail>
                        <p className="py-2.5 text-meta text-muted-foreground">{t("common.loading")}</p>
                      </ChildRail>
                    ) : (
                      <ChapterRow
                        row={row}
                        offline={state.offline}
                        sourceLoaded={sources.has(row.novel.novel.sourceId)}
                        selected={selecting ? isSelected(selection, row.novel.key, row.chapter.url) : null}
                        onToggleSelected={(range) => chooseChapter(row.novel, row.chapter.url, range)}
                        onDelete={(target) => setConfirmDelete({ count: 1, targets: [target] })}
                      />
                    )}
                  </div>
                );
              })}
            </div>
          )}
        </div>
      </div>

      {selecting && (
        <div role="region" aria-label={t("detail.selectionRegion")} className="shrink-0 border-t border-border-strong bg-popover px-6 py-2">
          <div className="mx-auto flex max-w-[820px] flex-wrap items-center gap-1">
            <IconButton side="top" label={t("detail.exitSelection")} onClick={finishSelection}>
              <X />
            </IconButton>
            <span className="px-1 text-meta font-semibold tabular-nums text-accent" aria-live="polite">
              {t("common.selectedCount", { count: summary.total })}
            </span>
            <Separator orientation="vertical" className="mx-1 data-[orientation=vertical]:h-4" />
            <Button variant="ghost" onClick={() => setSelection((prev) => toggleAll(prev, shown))}>
              {t("common.selectAll")}
            </Button>
            <div className="ms-auto flex flex-wrap items-center gap-1">
              {queued > 0 && (
                <Button variant="ghost" onClick={() => act("moveDownloadsToTop", ["QUEUED"])}>
                  <ChevronsUp className="text-accent" />
                  {t("queue.moveToTop")}
                </Button>
              )}
              {queued + downloading > 0 && (
                <Button variant="ghost" onClick={() => act("cancelDownloads", ["DOWNLOADING", "QUEUED"])}>
                  <X />
                  {t("downloads.cancelSelected")}
                </Button>
              )}
              {failed > 0 && (
                <>
                  <Button variant="ghost" disabled={state.offline} onClick={() => act("retryDownloads", ["FAILED"])}>
                    <RotateCcw className="text-accent" />
                    {t("common.retry")}
                  </Button>
                  <Button variant="ghost" onClick={() => act("cancelDownloads", ["FAILED"])}>
                    <X />
                    {t("queue.clearFailed")}
                  </Button>
                </>
              )}
              {summary.deletable > 0 && (
                <Button
                  variant="ghost"
                  className="text-destructive hover:bg-destructive-soft hover:text-destructive"
                  onClick={() =>
                    setConfirmDelete({ count: summary.deletable, targets: selectionTargets(selection, shown, ["DOWNLOADED"]) })
                  }
                >
                  <Trash2 />
                  {t("common.delete")}
                </Button>
              )}
            </div>
          </div>
        </div>
      )}

      {confirmDelete && (
        <ConfirmDialog
          title={confirmDelete.count === 1 ? t("detail.deleteDownloadTitle") : t("detail.deleteDownloadsTitle", { count: confirmDelete.count })}
          message={t("detail.deleteDownloadsMessage")}
          confirmLabel={t("common.delete")}
          onCancel={() => setConfirmDelete(null)}
          onConfirm={() => {
            send("deleteDownloaded", { targets: confirmDelete.targets });
            setConfirmDelete(null);
            finishSelection();
          }}
        />
      )}
      {confirmCancelAll && (
        <ConfirmDialog
          title={t("queue.cancelAllTitle")}
          message={t("queue.cancelAllMessage", { count: pending })}
          confirmLabel={t("queue.cancelAll")}
          onCancel={() => setConfirmCancelAll(false)}
          onConfirm={() => {
            setConfirmCancelAll(false);
            send("cancelAllDownloads");
          }}
        />
      )}
    </div>
  );
}

function Count({ value }: { value: number }) {
  return <span className="text-caption tabular-nums">{value}</span>;
}

function NovelRow({
  row,
  first,
  coverBaseUrl,
  selected,
  onToggleSelected,
  onToggleExpanded,
}: {
  row: Extract<DownloadRow, { type: "novel" }>;
  first: boolean;
  coverBaseUrl: string | null;
  /** Null outside selection. */
  selected: boolean | "indeterminate" | null;
  onToggleSelected: () => void;
  onToggleExpanded: () => void;
}) {
  const { t } = useI18n();
  const { novel, shown } = row.novel;
  const ref = { sourceId: novel.sourceId, novelUrl: novel.novelUrl };
  const selecting = selected !== null;
  return (
    <div className={cn("py-1", !first && "border-t border-border")}>
      <div
        className={cn(
          "group flex items-center gap-3 rounded-lg px-2 py-1.5 transition-colors",
          selected === true ? "bg-accent-soft/70" : "hover:bg-highlight focus-within:bg-highlight",
        )}
      >
        {selecting && (
          <Checkbox
            checked={selected}
            aria-label={t(selected === true ? "detail.deselectNamed" : "detail.selectNamed", { name: novel.title })}
            onCheckedChange={onToggleSelected}
          />
        )}
        <button
          type="button"
          aria-expanded={selecting ? undefined : row.expanded}
          onClick={selecting ? onToggleSelected : onToggleExpanded}
          className="flex min-w-0 flex-1 cursor-default items-center gap-3 rounded-control text-start"
        >
          <span className="h-12 w-9 shrink-0 overflow-hidden rounded-md border border-border bg-surface">
            <CoverImage src={coverUrl(coverBaseUrl, novel.thumbnailUrl)} alt="" iconClassName="size-3.5 opacity-45" />
          </span>
          <span className="min-w-0 flex-1">
            <span className="block truncate text-body font-semibold text-foreground">{novel.title}</span>
            {/* The whole novel's tallies, whatever the filter shows. */}
            <span className="block truncate text-meta tabular-nums text-muted-foreground">
              {TALLIES.filter(([s]) => novel.counts[s] > 0).map(([s, label], i) => (
                <span key={s}>
                  {i > 0 && " · "}
                  <span className={s === "FAILED" ? "text-destructive" : s === "DOWNLOADING" ? "text-accent" : undefined}>
                    {t(label, { count: novel.counts[s] })}
                  </span>
                </span>
              ))}
            </span>
          </span>
        </button>
        <div className="flex shrink-0 items-center gap-0.5">
          {!selecting && shown.QUEUED > 0 && (
            <IconButton
              size="sm"
              label={t("queue.moveNamedToTop", { title: novel.title })}
              tooltip={t("queue.moveToTop")}
              onClick={() => send("moveDownloadsToTop", { targets: [ref] })}
            >
              <ChevronsUp />
            </IconButton>
          )}
          {!selecting && (
            <IconButton
              size="sm"
              label={t("downloads.openNamed", { title: novel.title })}
              tooltip={t("downloads.openNovel")}
              onClick={() => send("openDownloadedBook", ref)}
            >
              <BookOpen />
            </IconButton>
          )}
          <IconButton size="sm" label={row.expanded ? t("downloads.collapse") : t("downloads.expand")} aria-expanded={row.expanded} onClick={onToggleExpanded}>
            <ChevronDown className={cn("transition-transform", row.expanded && "rotate-180")} />
          </IconButton>
        </div>
      </div>
    </div>
  );
}

/** Android's rail: a line under the novel's cover that ties its chapters to it. */
function ChildRail({ children }: { children: ReactNode }) {
  return (
    <div className="relative ps-[53px]">
      <span aria-hidden="true" className="pointer-events-none absolute inset-y-0 start-[25px] w-px bg-border-strong" />
      {children}
    </div>
  );
}

function ChapterRow({
  row,
  offline,
  sourceLoaded,
  selected,
  onToggleSelected,
  onDelete,
}: {
  row: Extract<DownloadRow, { type: "chapter" }>;
  offline: boolean;
  sourceLoaded: boolean;
  /** Null outside selection. */
  selected: boolean | null;
  onToggleSelected: (range: boolean) => void;
  onDelete: (target: DownloadTarget) => void;
}) {
  const { t } = useI18n();
  const { chapter } = row;
  const { novel } = row.novel;
  const title = chapter.name;
  const target = { sourceId: novel.sourceId, novelUrl: novel.novelUrl, chapterUrls: [chapter.url] };
  const selecting = selected !== null;
  const read = () => send("readDownload", { sourceId: novel.sourceId, novelUrl: novel.novelUrl, chapterUrl: chapter.url });
  const cancel = () => send("cancelDownloads", { targets: [target], states: ["DOWNLOADING", "QUEUED", "FAILED"] });
  const detail =
    chapter.state === "FAILED"
      ? chapter.error ?? t("queue.downloadFailed")
      : chapter.state === "QUEUED" && !sourceLoaded
        ? t("queue.waitingForSource")
        : null;
  const body = (
    <>
      <span className="block truncate text-body text-foreground">{title}</span>
      {detail && (
        <span className={cn("block truncate text-caption", chapter.state === "FAILED" ? "text-destructive" : "text-muted-foreground")}>{detail}</span>
      )}
    </>
  );
  return (
    <ChildRail>
      <div
        className={cn(
          "group flex min-h-10 items-center gap-2.5 rounded-control px-2 py-1 transition-colors",
          selected ? "bg-accent-soft/70" : "hover:bg-highlight focus-within:bg-highlight",
          row.last && "mb-2",
        )}
      >
        {selecting && (
          <Checkbox
            checked={selected}
            aria-label={t(selected ? "detail.deselectNamed" : "detail.selectNamed", { name: title })}
            onClick={(e) => onToggleSelected(e.shiftKey)}
          />
        )}
        <StateIcon state={chapter.state} />
        {selecting || chapter.state === "DOWNLOADED" ? (
          <button
            type="button"
            onClick={(e) => (selecting ? onToggleSelected(e.shiftKey) : read())}
            className="min-w-0 flex-1 cursor-default rounded-control py-0.5 text-start"
          >
            {body}
          </button>
        ) : (
          <div className="min-w-0 flex-1 py-0.5">{body}</div>
        )}
        {!selecting && (
          <div className="flex shrink-0 items-center gap-0.5">
            {chapter.state === "QUEUED" && (
              <IconButton size="sm" label={t("queue.moveNamedToTop", { title })} tooltip={t("queue.moveToTop")}
                onClick={() => send("moveDownloadsToTop", { targets: [target] })}>
                <ChevronsUp />
              </IconButton>
            )}
            {chapter.state === "FAILED" && (
              <IconButton size="sm" label={t("queue.retryNamed", { title })} tooltip={t("common.retry")} disabled={offline}
                onClick={() => send("retryDownloads", { targets: [target] })}>
                <RotateCcw />
              </IconButton>
            )}
            {chapter.state !== "DOWNLOADED" && (
              <IconButton size="sm"
                label={t(chapter.state === "FAILED" ? "queue.removeNamed" : "queue.cancelNamed", { title })}
                tooltip={t(chapter.state === "FAILED" ? "common.remove" : "queue.cancelDownload")}
                onClick={cancel}>
                <X />
              </IconButton>
            )}
            {chapter.state === "DOWNLOADED" && (
              <>
                <IconButton size="sm" label={t("downloads.readNamed", { title })} tooltip={t("downloads.read")} onClick={read}>
                  <Play />
                </IconButton>
                {!isImported(novel) && (
                  <IconButton size="sm" label={t("downloads.deleteNamed", { title })} tooltip={t("detail.deleteDownload")}
                    className="hover:bg-destructive-soft hover:text-destructive" onClick={() => onDelete(target)}>
                    <Trash2 />
                  </IconButton>
                )}
              </>
            )}
          </div>
        )}
      </div>
    </ChildRail>
  );
}

function StateIcon({ state }: { state: DownloadChapterState }) {
  const { t } = useI18n();
  const Icon = state === "DOWNLOADING" ? Loader2 : STATE_ICONS[state];
  return (
    <Icon
      role="img"
      aria-label={t(STATE_LABELS[state])}
      className={cn(
        "size-4 shrink-0",
        state === "DOWNLOADING" && "animate-spin text-accent motion-reduce:animate-none",
        state === "QUEUED" && "text-muted-foreground",
        state === "DOWNLOADED" && "text-accent",
        state === "FAILED" && "text-destructive",
      )}
    />
  );
}

/** Android's download settings sheet: one stepper, 1 to 5. */
function ParallelDownloads({ value, onChange }: { value: number; onChange: (count: number) => void }) {
  const { t } = useI18n();
  return (
    <Popover>
      <PopoverTrigger asChild>
        <Button variant="control" aria-label={`${t("queue.parallel")}: ${value}`}>
          <Gauge className="text-muted-foreground" />
          <span className="tabular-nums">{value}</span>
          <ChevronDown className={controlIndicator} />
        </Button>
      </PopoverTrigger>
      <PopoverContent
        align="end"
        aria-label={t("downloads.settings")}
        // Focusing the first button would open its tooltip over the hint.
        onOpenAutoFocus={(e) => {
          e.preventDefault();
          (e.currentTarget as HTMLElement).focus();
        }}
      >
        <div role="group" aria-label={t("queue.parallel")} className="flex items-center gap-3">
          <div className="min-w-0 flex-1">
            <p className="text-body font-medium">{t("queue.parallel")}</p>
            <p className="mt-0.5 text-meta text-muted-foreground">{t("queue.parallelHint")}</p>
          </div>
          <div className="flex shrink-0 items-center gap-1">
            <IconButton size="sm" variant="secondary" label={t("queue.fewerParallel")} disabled={value <= MIN_CONCURRENCY} onClick={() => onChange(value - 1)}>
              <Minus />
            </IconButton>
            <span className="w-5 text-center text-body font-medium tabular-nums" aria-live="polite">{value}</span>
            <IconButton size="sm" variant="secondary" label={t("queue.moreParallel")} disabled={value >= MAX_CONCURRENCY} onClick={() => onChange(value + 1)}>
              <Plus />
            </IconButton>
          </div>
        </div>
      </PopoverContent>
    </Popover>
  );
}
