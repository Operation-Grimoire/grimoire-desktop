import {
  BellDot,
  Wifi,
  Compass,
  Download,
  History,
  PanelLeftClose,
  PanelLeftOpen,
  Puzzle,
  Settings,
  VenetianMask,
  WifiOff,
  Library,
  Newspaper,
  RefreshCw,
} from "lucide-react";
import { useRef, type ReactNode, type Ref } from "react";
import { Tooltip, TooltipContent, TooltipTrigger } from "@/components/ui/tooltip";
import { cn } from "@/lib/utils";
import type { AppUpdate } from "../api/appUpdate";
import type { ReaderState, ViewName } from "../api/types";
import { useI18n } from "../i18n";
import { AppLogo } from "./AppLogo";
import { AppUpdateButton } from "./AppUpdateButton";
import { TaskMenu } from "./TaskMenu";
import { formatCount } from "../utils/format";
import { NAV_VIEWS, navOrder, type NavView } from "../utils/navOrder";
import { platform } from "../utils/platform";
import { windowDragProps } from "../utils/windowDrag";

const MOD_KEY = platform === "macos" ? "Cmd" : "Ctrl";

const NAV_ICONS: Record<NavView, typeof Library> = {
  LIBRARY: Library,
  UPDATES: BellDot,
  HISTORY: History,
  DOWNLOADS: Download,
  BROWSE: Compass,
  NOVEL_UPDATES: Newspaper,
  EXTENSIONS: Puzzle,
  SETTINGS: Settings,
};

interface SidebarProps {
  state: ReaderState;
  appUpdate: AppUpdate;
  activeSection: ViewName;
  /** True when the active view is a child view inside [activeSection] (BookDetail, a Browse source, or a NovelUpdates series). */
  inSubView?: boolean;
  compact: boolean;
  showNovelUpdates?: boolean;
  onToggleCompact: () => void;
  onNavigate: (view: ViewName) => void;
  onToggleIncognito: () => void;
  /** Turns offline mode on or off. */
  onSetOffline: (offline: boolean) => void;
}

export function Sidebar({
  state,
  appUpdate,
  activeSection,
  inSubView = false,
  compact,
  showNovelUpdates = false,
  onToggleCompact,
  onNavigate,
  onToggleIncognito,
  onSetOffline,
}: SidebarProps) {
  const { t, dir } = useI18n();
  const extensionsButton = useRef<HTMLButtonElement>(null);
  const unreadUpdates = state.updates.filter((u) => !u.read && !u.locked).length;
  const extensionUpdates = state.extensionRows.filter((r) => r.status === "UPDATE").length;
  const order = navOrder({ hasDownloads: Boolean(state.downloadQueue), showNovelUpdates });
  // The sidebar sits on the start edge, so tooltips open toward the content.
  const tipSide = dir === "rtl" ? "left" : "right";

  /** What an entry shows beyond its icon and label. */
  const status: Partial<Record<NavView, Partial<SidebarItemProps>>> = {
    UPDATES: {
      count: unreadUpdates,
      spinning: state.libraryUpdate != null,
      alert: state.updateIssues.some((i) => i.severity === "ERROR"),
    },
    DOWNLOADS: { count: state.downloadQueue?.queued, alert: Boolean(state.downloadQueue?.failed) },
    EXTENSIONS: { buttonRef: extensionsButton, count: extensionUpdates, highlightCount: extensionUpdates > 0 },
  };
  const item = (view: NavView) => (
    <SidebarItem
      key={view}
      icon={NAV_ICONS[view]}
      label={t(NAV_VIEWS[view].label)}
      tourId={NAV_VIEWS[view].tourId}
      shortcut={`${MOD_KEY}+${order.indexOf(view) + 1}`}
      side={tipSide}
      compact={compact}
      active={activeSection === view}
      inSubView={activeSection === view && inSubView}
      onClick={() => onNavigate(view)}
      {...status[view]}
    />
  );

  return (
    <aside
      className={cn(
        "flex h-full shrink-0 flex-col border-e border-border bg-sidebar pb-3 transition-[width] duration-150",
        compact ? "w-[60px] px-2" : "w-[228px] px-3",
      )}
    >
      {/* Brand header — native window drag region */}
      <div
        {...windowDragProps}
        className={cn(
          "flex h-[52px] shrink-0 items-center",
          compact ? "justify-center" : "gap-2.5 px-1.5",
        )}
      >
        <AppLogo size="sm" />
        {!compact && (
          <>
            <span className="flex-1 text-title font-semibold tracking-[-0.015em] text-foreground">
              {t("common.appName")}
            </span>
            <SidebarIconButton label={t("nav.collapseSidebar")} side={tipSide} onClick={onToggleCompact}>
              <PanelLeftClose className="size-3.5 rtl:-scale-x-100" />
            </SidebarIconButton>
          </>
        )}
      </div>

      {compact && (
        <SidebarIconButton label={t("nav.expandSidebar")} side={tipSide} onClick={onToggleCompact} className="mb-1 w-full">
          <PanelLeftOpen className="size-3.5 rtl:-scale-x-100" />
        </SidebarIconButton>
      )}

      <nav aria-label={t("nav.primary")} className="flex min-h-0 flex-1 flex-col gap-0.5 overflow-y-auto">
        {order.filter((view) => view !== "SETTINGS").map(item)}
      </nav>

      <AppUpdateButton update={appUpdate} variant={compact ? "sidebar-compact" : "sidebar"} />

      <TaskMenu
        state={state}
        fallbackFocus={extensionsButton}
        compact={compact}
        onOpenDownloads={() => onNavigate("DOWNLOADS")}
      />

      {/* Pinned footer: session switches and Settings on the same 34px rhythm */}
      <div className="mt-2 flex flex-col gap-0.5 border-t border-border/60 pt-2">
        <StatusToggle
          icon={VenetianMask}
          tourId="incognito"
          label={t("nav.incognito")}
          tooltip={t("privacy.incognitoHint")}
          on={!state.historyRecording}
          compact={compact}
          side={tipSide}
          onClick={onToggleIncognito}
        />
        <StatusToggle
          icon={state.offline ? WifiOff : Wifi}
          tourId="offline"
          label={t("settings.offlineMode")}
          tooltip={state.offline ? t("nav.offlineTitle") : t("nav.onlineTitle")}
          on={state.offline}
          tone="warn"
          compact={compact}
          side={tipSide}
          onClick={() => onSetOffline(!state.offline)}
        />
        {item("SETTINGS")}
      </div>
    </aside>
  );
}

/** A small square button with a themed tooltip, for sidebar chrome. */
function SidebarIconButton({
  label,
  tooltip,
  side,
  className,
  onClick,
  children,
}: {
  label: string;
  tooltip?: string;
  side: "left" | "right";
  className?: string;
  onClick: () => void;
  children: ReactNode;
}) {
  return (
    <Tooltip>
      <TooltipTrigger asChild>
        <button
          type="button"
          aria-label={label}
          onClick={onClick}
          className={cn(
            "flex h-8 min-w-8 items-center justify-center rounded-lg text-faint transition-colors hover:bg-highlight hover:text-foreground",
            className,
          )}
        >
          {children}
        </button>
      </TooltipTrigger>
      <TooltipContent side={side}>{tooltip ?? label}</TooltipContent>
    </Tooltip>
  );
}

/** A session switch (incognito, offline): full labeled row when expanded, icon button when collapsed. */
function StatusToggle({
  icon: Icon,
  tourId,
  label,
  tooltip,
  on,
  tone = "accent",
  compact,
  side,
  onClick,
}: {
  icon: typeof Library;
  tourId: string;
  label: string;
  tooltip: string;
  on: boolean;
  tone?: "accent" | "warn";
  compact: boolean;
  side: "left" | "right";
  onClick: () => void;
}) {
  return (
    <Tooltip>
      <TooltipTrigger asChild>
        <button
          type="button"
          role="switch"
          aria-checked={on}
          aria-label={label}
          aria-description={tooltip}
          data-tour={`nav-${tourId}`}
          onClick={onClick}
          className={cn(
            "group flex w-full shrink-0 items-center rounded-lg text-body transition-colors duration-75",
            !compact && tourId === "incognito" ? "min-h-8 py-1.5" : "h-8",
            compact ? "justify-center px-0" : "gap-2.5 px-2.5",
            on
              ? tone === "warn"
                ? "bg-warn-soft text-warn hover:brightness-110"
                : "bg-accent-soft text-accent hover:brightness-110"
              : "text-muted-foreground hover:bg-highlight hover:text-foreground",
          )}
        >
          <Icon
            className={cn(
              "size-[17px] shrink-0 stroke-[1.75] transition-colors",
              on
                ? tone === "warn"
                  ? "text-warn"
                  : "text-accent"
                : "text-muted-foreground group-hover:text-foreground",
            )}
          />
          {!compact && (
            <>
              <span className="min-w-0 flex-1 text-start">
                <span className="block">{label}</span>
                {tourId === "incognito" && <span className="block text-meta leading-snug">{tooltip}</span>}
              </span>
              <span
                aria-hidden="true"
                className={cn(
                  "inline-flex h-4 w-7 shrink-0 items-center rounded-full p-0.5 transition-colors",
                  on
                    ? tone === "warn"
                      ? "bg-warn"
                      : "bg-accent"
                    : "bg-control-border-hover",
                )}
              >
                <span
                  className={cn(
                    "block size-3 rounded-full bg-white shadow-sm transition-transform",
                    on ? "translate-x-3 rtl:-translate-x-3" : "translate-x-0",
                  )}
                />
              </span>
            </>
          )}
        </button>
      </TooltipTrigger>
      <TooltipContent side={side}>{compact ? `${label}: ${tooltip}` : tooltip}</TooltipContent>
    </Tooltip>
  );
}

interface SidebarItemProps {
  icon: typeof Library;
  label: string;
  /** Stable hook for guided tours, independent of the translated label. */
  tourId: string;
  shortcut?: string;
  side: "left" | "right";
  compact: boolean;
  count?: number;
  highlightCount?: boolean;
  active: boolean;
  inSubView?: boolean;
  spinning?: boolean;
  alert?: boolean;
  buttonRef?: Ref<HTMLButtonElement>;
  onClick: () => void;
}

function SidebarItem({
  icon: Icon,
  label,
  tourId,
  shortcut,
  side,
  compact,
  count,
  highlightCount = false,
  active,
  inSubView = false,
  onClick,
  spinning = false,
  alert = false,
  buttonRef,
}: SidebarItemProps) {
  const { t } = useI18n();
  const compactAriaLabel = [
    label,
    typeof count === "number" && count > 0 ? `${count}` : null,
    spinning ? t("nav.updating") : alert ? t("nav.hasIssues") : null,
  ]
    .filter(Boolean)
    .join(", ");

  return (
    <Tooltip>
      <TooltipTrigger asChild>
        <button
          ref={buttonRef}
          type="button"
          data-tour={`nav-${tourId}`}
          aria-label={compact ? compactAriaLabel : undefined}
          aria-current={active ? (inSubView ? "true" : "page") : undefined}
          onClick={onClick}
          className={cn(
            "group relative flex h-8 w-full shrink-0 items-center rounded-lg text-body transition-colors duration-75",
            compact ? "justify-center px-0" : "gap-2.5 px-2.5",
            active
              ? inSubView
                ? "bg-highlight text-foreground hover:bg-selected"
                : "bg-selected text-foreground"
              : "text-muted-foreground hover:bg-highlight hover:text-foreground",
          )}
        >
          <Icon
            className={cn(
              "size-[17px] shrink-0 stroke-[1.75] transition-colors",
              active ? "text-accent" : "text-muted-foreground group-hover:text-foreground",
            )}
          />
          {!compact && (
            <>
              <span className="flex-1 truncate text-start">{label}</span>
              {spinning && <RefreshCw className="size-3 animate-spin text-accent" aria-label={t("nav.updating")} />}
              {alert && !spinning && <span className="size-1.5 rounded-full bg-destructive" aria-label={t("nav.issues")} />}
              {typeof count === "number" && count > 0 && (
                <span
                  className={
                    highlightCount
                      ? "rounded-full bg-accent px-1.5 text-caption font-semibold text-accent-foreground tabular-nums"
                      : "text-caption text-faint tabular-nums"
                  }
                >
                  {formatCount(count)}
                </span>
              )}
            </>
          )}
          {compact && (spinning || alert || (highlightCount && typeof count === "number" && count > 0)) && (
            <span
              aria-hidden="true"
              className={cn("absolute end-2 top-2 size-1.5 rounded-full", alert ? "bg-destructive" : "bg-accent")}
            />
          )}
        </button>
      </TooltipTrigger>
      <TooltipContent side={side}>
        {label}
        {shortcut && <kbd className="ms-2 font-sans text-faint">{shortcut}</kbd>}
      </TooltipContent>
    </Tooltip>
  );
}
