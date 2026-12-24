import {
  BellDot,
  Wifi,
  BookOpen,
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
import { AppUpdateButton } from "./AppUpdateButton";
import { TaskMenu } from "./TaskMenu";
import { NAV_VIEWS, navGroups, navOrder, type NavView } from "../utils/navOrder";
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
  const navOptions = { hasDownloads: Boolean(state.downloadQueue), showNovelUpdates };
  const groups = navGroups(navOptions);
  const order = navOrder(navOptions);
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
        <div className="flex size-7 shrink-0 items-center justify-center rounded-lg bg-accent-soft text-accent">
          <BookOpen className="size-4 stroke-[2]" />
        </div>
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

      <nav aria-label={t("nav.primary")} className="flex min-h-0 flex-1 flex-col overflow-y-auto">
        <NavGroup label={t("nav.groupRead")}>{groups.read.map(item)}</NavGroup>
        <NavGroup label={t("nav.groupDiscover")}>{groups.discover.map(item)}</NavGroup>
      </nav>

      <AppUpdateButton update={appUpdate} variant={compact ? "sidebar-compact" : "sidebar"} />

      <TaskMenu
        state={state}
        fallbackFocus={extensionsButton}
        compact={compact}
        onOpenDownloads={() => onNavigate("DOWNLOADS")}
      />

      {/* Pinned footer: Settings plus the session switches */}
      <div className={cn("flex pt-3", compact ? "flex-col items-stretch gap-0.5" : "items-center gap-1")}>
        <div className={compact ? undefined : "min-w-0 flex-1"}>{groups.footer.map(item)}</div>
        <StatusToggle
          icon={VenetianMask}
          tourId="incognito"
          label={t("nav.incognito")}
          tooltip={state.historyRecording ? t("nav.incognitoOffTooltip") : t("nav.incognitoOnTooltip")}
          on={!state.historyRecording}
          side={tipSide}
          onClick={onToggleIncognito}
        />
        <StatusToggle
          icon={state.offline ? WifiOff : Wifi}
          tourId="offline"
          label={t("nav.offline")}
          tooltip={state.offline ? t("nav.offlineTitle") : t("nav.onlineTitle")}
          on={state.offline}
          tone="warn"
          side={tipSide}
          onClick={() => onSetOffline(!state.offline)}
        />
      </div>
    </aside>
  );
}

/** A run of related sidebar items, set apart by space; [label] names it for screen readers. */
function NavGroup({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div role="group" aria-label={label} className="flex flex-col gap-0.5 not-first:mt-4">
      {children}
    </div>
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

/** A session switch (incognito, offline) shown as an icon that lights up while on. */
function StatusToggle({
  icon: Icon,
  tourId,
  label,
  tooltip,
  on,
  tone = "accent",
  side,
  onClick,
}: {
  icon: typeof Library;
  tourId: string;
  label: string;
  tooltip: string;
  on: boolean;
  tone?: "accent" | "warn";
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
          data-tour={`nav-${tourId}`}
          onClick={onClick}
          className={cn(
            "flex h-8 min-w-8 items-center justify-center rounded-lg transition-colors",
            on
              ? tone === "warn"
                ? "bg-warn-soft text-warn hover:brightness-110"
                : "bg-accent-soft text-accent hover:brightness-110"
              : "text-faint hover:bg-highlight hover:text-foreground",
          )}
        >
          <Icon className="size-4 stroke-[1.75]" />
        </button>
      </TooltipTrigger>
      <TooltipContent side={side}>{tooltip}</TooltipContent>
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
          aria-current={active ? "page" : undefined}
          onClick={onClick}
          className={cn(
            "group relative flex h-8 w-full items-center rounded-lg text-body transition-colors duration-75",
            compact ? "justify-center px-0" : "gap-2.5 px-2.5",
            active
              ? "bg-selected text-foreground"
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
                      ? "rounded-full bg-accent px-1.5 text-[10px] font-semibold text-accent-foreground tabular-nums"
                      : "text-caption text-faint tabular-nums"
                  }
                >
                  {count}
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
