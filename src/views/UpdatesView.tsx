import { useEffect, useMemo, useState, type ReactNode } from "react";
import { AlertTriangle, BellDot, Check, CircleAlert, Download, MoreHorizontal, X } from "lucide-react";
import type { ReaderState, UpdateEntry, UpdateIssue } from "../api/types";
import { updateScopeSuffix } from "../utils/taskLog";
import { coverUrl, rpc } from "../api/client";
import { HeaderBar } from "../components/HeaderBar";
import { EmptyState } from "../components/EmptyState";
import { LibraryUpdateButton } from "../components/LibraryUpdateButton";
import { ConfirmDialog } from "../components/ConfirmDialog";
import { ChapterName } from "../components/ChapterName";
import { updateIssueMessage } from "../utils/chapterListing";
import { CoverThumb } from "../components/CoverThumb";
import { FilterChip } from "../components/FilterChip";
import { PageToolbar } from "../components/PageToolbar";
import { pageColumn, pageScroll, textAction } from "../components/page";
import { VirtualRows } from "./VirtualRows";
import { useScrollContainer } from "../utils/scrollMemory";
import { formatCount } from "../utils/format";
import {
  filterUpdateEntries,
  groupUpdatesByDay,
  markableUnreadIds,
  resolveSubscribedFilter,
  subscribedNovelKeys,
  updateRows,
  type NovelUpdateGroup,
} from "../utils/updateFilters";
import { createDayLabel, relativeTime } from "../utils/timeLabels";
import { useI18n } from "../i18n";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { IconButton } from "@/components/ui/icon-button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { Tabs, TabsList, TabsTrigger } from "@/components/ui/tabs";
import { cn } from "@/lib/utils";

type Tab = "UPDATES" | "ISSUES";

export function UpdatesView({
  state,
  coverBaseUrl,
}: {
  state: ReaderState;
  coverBaseUrl: string | null;
}) {
  const { t, lang } = useI18n();
  const [tab, setTab] = useState<Tab>("UPDATES");
  const { scrollRef, scroller } = useScrollContainer(`updates:${tab}`);
  const [expanded, setExpanded] = useState<Set<string>>(() => new Set());
  const [confirmClear, setConfirmClear] = useState(false);
  const [confirmClearIssues, setConfirmClearIssues] = useState(false);
  const [unreadOnly, setUnreadOnly] = useState(false);
  const [subscribedOnly, setSubscribedOnly] = useState(false);

  // Fall back to the feed once every issue is resolved.
  useEffect(() => {
    if (tab === "ISSUES" && state.updateIssues.length === 0) setTab("UPDATES");
  }, [tab, state.updateIssues.length]);

  const subscribedKeys = useMemo(() => subscribedNovelKeys(state.library), [state.library]);
  const hasSubscriptions = subscribedKeys.size > 0;
  const effectiveSubscribedOnly = resolveSubscribedFilter(subscribedOnly, subscribedKeys.size);

  // Reset the notification filter if the last visible subscribed novel disappears.
  useEffect(() => {
    if (subscribedOnly && !hasSubscriptions) setSubscribedOnly(false);
  }, [subscribedOnly, hasSubscriptions]);

  const visible = useMemo(
    () =>
      filterUpdateEntries(state.updates, {
        unreadOnly,
        subscribedOnly: effectiveSubscribedOnly,
        subscribedKeys,
      }),
    [state.updates, unreadOnly, effectiveSubscribedOnly, subscribedKeys],
  );

  // Day → novel groups, computed after Unread and Notifications filters.
  const days = useMemo(() => groupUpdatesByDay(visible, createDayLabel(lang)), [visible, lang]);
  const rows = useMemo(() => updateRows(days, expanded), [days, expanded]);
  const toggleGroup = (key: string) => {
    setExpanded((prev) => {
      const next = new Set(prev);
      if (!next.delete(key)) next.add(key);
      return next;
    });
  };

  // Mark-all only acts on unlocked unread entries currently shown by the active filters.
  const unreadIds = useMemo(() => markableUnreadIds(visible), [visible]);
  const hasActiveFilter = unreadOnly || effectiveSubscribedOnly;
  const hasSubscribedUpdates = useMemo(
    () =>
      effectiveSubscribedOnly &&
      unreadOnly &&
      filterUpdateEntries(state.updates, {
        unreadOnly: false,
        subscribedOnly: true,
        subscribedKeys,
      }).length > 0,
    [effectiveSubscribedOnly, unreadOnly, state.updates, subscribedKeys],
  );
  const last = state.lastLibraryUpdate;

  return (
    <div className="flex h-full flex-col">
      <HeaderBar
        title={
          <h1 className="text-title font-semibold tracking-[-0.015em]">
            {t("updates.title")}
          </h1>
        }
        actions={
          <>
            {tab === "UPDATES" && state.updates.length > 0 && (
              <Button
                disabled={unreadIds.length === 0}
                onClick={() => void rpc("markUpdatesRead", { ids: unreadIds, read: true }).catch(() => {})}
              >
                {t("updates.markAllRead")}
              </Button>
            )}
            {tab === "ISSUES" && (
              <Button
                disabled={state.offline || state.updateIssues.every((i) => i.retrying)}
                onClick={() => void rpc("retryAllUpdateIssues").catch(() => {})}
              >
                {t("updates.retryAll")}
              </Button>
            )}
            <LibraryUpdateButton state={state} />
          </>
        }
        overflow={
          (tab === "UPDATES" && state.updates.length > 0) || tab === "ISSUES" ? (
            <DropdownMenu>
              <DropdownMenuTrigger asChild>
                <Button variant="ghost" size="icon" aria-label={t("updates.moreActions")}>
                  <MoreHorizontal className="size-4" />
                </Button>
              </DropdownMenuTrigger>
              <DropdownMenuContent align="end" className="min-w-[200px]">
                {tab === "UPDATES" ? (
                  <DropdownMenuItem variant="destructive" onSelect={() => setConfirmClear(true)}>
                    {t("updates.clear")}
                  </DropdownMenuItem>
                ) : (
                  <DropdownMenuItem variant="destructive" onSelect={() => setConfirmClearIssues(true)}>
                    {t("updates.dismissAllIssues")}
                  </DropdownMenuItem>
                )}
              </DropdownMenuContent>
            </DropdownMenu>
          ) : undefined
        }
      />

      {(state.updateIssues.length > 0 || state.updates.length > 0 || last) && (
        <PageToolbar>
          {state.updateIssues.length > 0 && (
            <Tabs value={tab} onValueChange={(v) => setTab(v as Tab)}>
              <TabsList aria-label={t("updates.title")}>
                <TabsTrigger value="UPDATES">{t("updates.title")}</TabsTrigger>
                <TabsTrigger value="ISSUES">
                  {t("updates.issues")}
                  <span className="tabular-nums text-faint">{formatCount(state.updateIssues.length)}</span>
                </TabsTrigger>
              </TabsList>
            </Tabs>
          )}
          {tab === "UPDATES" && state.updates.length > 0 && (
            <div className="flex flex-wrap items-center gap-1.5">
              <FilterChip label={t("library.filterUnread")} state={unreadOnly} onClick={() => setUnreadOnly((v) => !v)} />
              {hasSubscriptions && (
                <FilterChip
                  label={t("library.filterNotifications")}
                  state={effectiveSubscribedOnly}
                  onClick={() => setSubscribedOnly((v) => !v)}
                />
              )}
            </div>
          )}
          {last && !state.libraryUpdate && (
            <span className={cn("ms-auto text-meta", last.failed ? "text-destructive" : "text-muted-foreground")}>
              {last.failed ? t("updates.failed") : last.cancelled ? t("updates.cancelled") : t("updates.lastUpdated")}
              {updateScopeSuffix(last)} {relativeTime(last.finishedAt)}
            </span>
          )}
        </PageToolbar>
      )}

      <div key={tab} ref={scrollRef} className={pageScroll}>
        <div className={pageColumn}>
          {tab === "UPDATES" ? (
            days.length === 0 ? (
              <EmptyState
                icon={BellDot}
                title={
                  hasActiveFilter && state.updates.length > 0
                    ? unreadOnly && (!effectiveSubscribedOnly || hasSubscribedUpdates)
                      ? t("updates.caughtUp")
                      : t("browse.noResults")
                    : t("updates.noneYet")
                }
                subtitle={
                  state.library.length === 0
                    ? t("updates.emptyNoLibrary")
                    : undefined
                }
                actionLabel={hasActiveFilter && state.updates.length > 0 ? t("common.clearFilters") : undefined}
                onAction={
                  hasActiveFilter && state.updates.length > 0
                    ? () => {
                        setUnreadOnly(false);
                        setSubscribedOnly(false);
                      }
                    : undefined
                }
              />
            ) : (
              <VirtualRows scroller={scroller} rows={rows}>
                {(row, index) => {
                  switch (row.kind) {
                    case "day":
                      return (
                        <h2 className={cn("pb-2 text-title font-semibold text-foreground", index > 0 && "pt-6")}>
                          {row.label}
                        </h2>
                      );
                    case "novel":
                      return (
                        <div className={row.first ? undefined : "pt-4"}>
                          <NovelHeader group={row.group} coverBaseUrl={coverBaseUrl} busy={state.busy} offline={state.offline} />
                        </div>
                      );
                    case "chapter":
                      return (
                        <div className="ps-12">
                          <ChapterRow entry={row.entry} busy={state.busy} offline={state.offline} />
                        </div>
                      );
                    case "toggle":
                      return (
                        <button
                          type="button"
                          aria-expanded={row.expanded}
                          onClick={() => toggleGroup(row.key)}
                          className={cn(textAction, "ms-12 block py-1.5")}
                        >
                          {row.expanded ? t("updates.showFewer") : t("updates.showMore", { count: row.remaining })}
                        </button>
                      );
                  }
                }}
              </VirtualRows>
            )
          ) : (
            <IssuesList scroller={scroller} issues={state.updateIssues} offline={state.offline} />
          )}
        </div>
      </div>

      {confirmClear && (
        <ConfirmDialog
          title={t("updates.clearTitle")}
          message={t("updates.clearMessage")}
          confirmLabel={t("common.clear")}
          onCancel={() => setConfirmClear(false)}
          onConfirm={() => {
            setConfirmClear(false);
            void rpc("clearUpdates").catch(() => {});
          }}
        />
      )}
      {confirmClearIssues && (
        <ConfirmDialog
          title={t("updates.dismissAllTitle")}
          message={t("updates.dismissAllMessage")}
          confirmLabel={t("updates.dismissAll")}
          onCancel={() => setConfirmClearIssues(false)}
          onConfirm={() => {
            setConfirmClearIssues(false);
            void rpc("clearUpdateIssues").catch(() => {});
          }}
        />
      )}
    </div>
  );
}

function NovelHeader({
  group,
  coverBaseUrl,
  busy,
  offline,
}: {
  group: NovelUpdateGroup;
  coverBaseUrl: string | null;
  busy: boolean;
  offline: boolean;
}) {
  const { t } = useI18n();
  const img = coverUrl(coverBaseUrl, group.thumbnailUrl);
  const unread = group.entries.filter((e) => !e.read && !e.locked).map((e) => e.id);
  const downloadable = group.entries.filter((e) => !e.downloaded && !e.locked).map((e) => e.id);
  const open = () => void rpc("openSaved", { sourceId: group.sourceId, novelUrl: group.novelUrl, origin: "UPDATES" });
  return (
    <div className="relative flex items-center ps-12">
      {/* The 48px cover extends alongside the first chapter without changing the header height. */}
      <button type="button" tabIndex={-1} aria-hidden onClick={open} className="absolute start-0 top-1 z-10 cursor-default">
        <CoverThumb src={img} />
      </button>
      <button
        type="button"
        onClick={open}
        className="flex h-8 min-w-0 flex-1 cursor-default items-center text-start text-body font-semibold text-foreground hover:underline"
      >
        <span dir="auto" className="truncate">{group.novelTitle}</span>
      </button>
      <div className="flex shrink-0 items-center gap-0.5">
        {downloadable.length > 1 && (
          <IconButton
            size="sm"
            label={t("updates.downloadAll")}
            disabled={busy || offline}
            onClick={() => rpc("downloadUpdates", { ids: downloadable })}
          >
            <Download />
          </IconButton>
        )}
        {unread.length > 1 ? (
          <RowMenu name={group.novelTitle}>
            <DropdownMenuItem onSelect={() => void rpc("markUpdatesRead", { ids: unread, read: true })}>
              {t("updates.markAllReadShort")}
            </DropdownMenuItem>
          </RowMenu>
        ) : (
          <span className="size-7" />
        )}
      </div>
    </div>
  );
}

function RowMenu({ name, children }: { name: string; children: ReactNode }) {
  const { t } = useI18n();
  return (
    <DropdownMenu>
      <DropdownMenuTrigger asChild>
        <Button variant="ghost" size="icon-sm" aria-label={t("common.actionsFor", { name })}>
          <MoreHorizontal />
        </Button>
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end">{children}</DropdownMenuContent>
    </DropdownMenu>
  );
}

function ChapterRow({ entry, busy, offline }: { entry: UpdateEntry; busy: boolean; offline: boolean }) {
  const { t } = useI18n();
  const canOpen = !entry.locked && (!offline || entry.downloaded);
  return (
    <div className="-mx-3 flex min-h-8 items-center gap-0.5 rounded-control px-3 transition-colors hover:bg-highlight">
      <button
        type="button"
        disabled={!canOpen}
        onClick={() => rpc("readUpdate", { id: entry.id })}
        className="relative flex min-w-0 flex-1 cursor-default items-center gap-2 py-1.5 text-start disabled:cursor-not-allowed"
      >
        <ChapterName
          name={entry.chapterName}
          number={entry.chapterNumber}
          className={cn("text-body", entry.read || !canOpen ? "text-faint" : "text-foreground")}
        />
        {/* Outside the cut-off name: positioned text inside it made the page scroll sideways. */}
        {!entry.read && !entry.locked && <span className="sr-only">, {t("library.filterUnread")}</span>}
        {entry.locked && <Badge variant="gold">{t("updates.locked")}</Badge>}
        {entry.unlocked && !entry.locked && <Badge variant="gold">{t("updates.unlocked")}</Badge>}
      </button>
      {entry.downloaded ? (
        <span role="img" aria-label={t("updates.saved")} className="flex size-7 items-center justify-center text-muted-foreground">
          <Check className="size-3.5" />
        </span>
      ) : (
        !entry.locked && (
          <IconButton size="sm" label={t("updates.download")} disabled={busy || offline} onClick={() => rpc("downloadUpdates", { ids: [entry.id] })}>
            <Download />
          </IconButton>
        )
      )}
      <RowMenu name={entry.chapterName}>
        {!entry.locked && (
          <DropdownMenuItem onSelect={() => void rpc("markUpdatesRead", { ids: [entry.id], read: !entry.read })}>
            {entry.read ? t("updates.markUnread") : t("updates.markRead")}
          </DropdownMenuItem>
        )}
        <DropdownMenuItem onSelect={() => void rpc("removeUpdates", { ids: [entry.id] })}>{t("updates.removeFromList")}</DropdownMenuItem>
      </RowMenu>
    </div>
  );
}

function IssuesList({ scroller, issues, offline }: {
  scroller: HTMLElement | null;
  issues: UpdateIssue[];
  offline: boolean;
}) {
  const { t } = useI18n();
  const rows = useMemo(() => issues.map((issue) => ({
    key: `${issue.sourceId}:${issue.novelUrl}`, height: 52, issue,
  })), [issues]);
  return (
    <VirtualRows scroller={scroller} rows={rows} cacheKey="issues">
      {({ issue }) => {
        const isError = issue.severity === "ERROR";
        const Icon = isError ? CircleAlert : AlertTriangle;
        return (
          <div
            className="-mx-3 flex items-center gap-3 rounded-control px-3 py-2 transition-colors hover:bg-highlight"
          >
            <Icon className={cn("size-4 shrink-0", isError ? "text-destructive" : "text-warn")} />
            <button
              type="button"
              onClick={() => rpc("openSaved", { sourceId: issue.sourceId, novelUrl: issue.novelUrl, origin: "UPDATES" })}
              className="min-w-0 flex-1 cursor-default text-start"
            >
              <span dir="auto" className="block truncate text-body font-medium text-foreground">{issue.novelTitle}</span>
              <span className="block text-meta wrap-anywhere text-muted-foreground">{updateIssueMessage(issue.message, t)}</span>
            </button>
            <Button
              disabled={issue.retrying || offline}
              onClick={() => rpc("retryUpdateIssue", { sourceId: issue.sourceId, novelUrl: issue.novelUrl })}
            >
              {issue.retrying ? t("updates.retrying") : t("updates.retry")}
            </Button>
            <IconButton
              label={t("updates.dismiss")}
              onClick={() => rpc("dismissUpdateIssue", { sourceId: issue.sourceId, novelUrl: issue.novelUrl })}
            >
              <X />
            </IconButton>
          </div>
        );
      }}
    </VirtualRows>
  );
}
