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
import { useTrafficLights } from "./WindowControls";
import { platform } from "../utils/platform";

const MOD_KEY = platform === "macos" ? "Cmd" : "Ctrl";

interface SidebarProps {
  state: ReaderState;
  appUpdate: AppUpdate;
  activeSection: ViewName;
  compact: boolean;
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
  onToggleCompact,
  onNavigate,
  onToggleIncognito,
  onSetOffline,
}: SidebarProps) {
  const { t, dir } = useI18n();
  const lights = useTrafficLights() && dir === "ltr";
  const extensionsButton = useRef<HTMLButtonElement>(null);
  const unreadUpdates = state.updates.filter((u) => !u.read && !u.locked).length;
  const installedCount = state.extensionRows.filter(
    (r) => r.status === "INSTALLED" || r.status === "UPDATE",
  ).length;
  const extensionUpdates = state.extensionRows.filter((r) => r.status === "UPDATE").length;
  // Shortcut numbers keep their long-standing order (see App.tsx), independent of the grouping.
  const shortcutFor = (view: ViewName): string | undefined => {
    const order: ViewName[] = state.downloadQueue
      ? ["LIBRARY", "UPDATES", "DOWNLOADS", "BROWSE", "HISTORY", "EXTENSIONS", "SETTINGS"]
      : ["LIBRARY", "UPDATES", "BROWSE", "HISTORY", "EXTENSIONS", "SETTINGS"];
    const i = order.indexOf(view);
    return i < 0 ? undefined : `${MOD_KEY}+${i + 1}`;
  };
  // The sidebar sits on the start edge, so tooltips open toward the content.
  const tipSide = dir === "rtl" ? "left" : "right";

  return (
    <aside
      className={cn(
        "flex h-full shrink-0 flex-col border-e border-border bg-sidebar pb-3 transition-[width] duration-150",
        compact ? "w-[60px] px-2" : "w-[228px] px-3",
      )}
    >
      {/* Brand header — native window drag region */}
      <div
        data-tauri-drag-region
        className={cn(
          "flex h-[52px] shrink-0 items-center",
          compact ? "justify-center" : "gap-2.5 px-1.5",
          // 12px sidebar padding + 64px clears the native buttons. Compact
          // leaves this entire row empty, with the expand toggle below it.
          lights && !compact && "ps-16",
        )}
      >
        {!lights && (
          <div
            data-tauri-drag-region
            className="flex size-7 shrink-0 items-center justify-center rounded-lg bg-accent-soft text-accent"
          >
            <BookOpen className="size-4 stroke-[2]" />
          </div>
        )}
        {!compact && (
          <>
            <span data-tauri-drag-region className="flex-1 text-[14px] font-semibold tracking-[-0.015em] text-foreground">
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
        <NavGroup label={t("nav.groupRead")} compact={compact} first>
          <SidebarItem
            icon={Library}
            label={t("nav.library")}
            tourId="library"
            shortcut={shortcutFor("LIBRARY")}
            side={tipSide}
            compact={compact}
            count={state.library.length}
            active={activeSection === "LIBRARY"}
            onClick={() => onNavigate("LIBRARY")}
          />
          <SidebarItem
            icon={BellDot}
            label={t("nav.updates")}
            tourId="updates"
            shortcut={shortcutFor("UPDATES")}
            side={tipSide}
            compact={compact}
            count={unreadUpdates}
            spinning={state.libraryUpdate != null}
            alert={state.updateIssues.some((i) => i.severity === "ERROR")}
            active={activeSection === "UPDATES"}
            onClick={() => onNavigate("UPDATES")}
          />
          <SidebarItem
            icon={History}
            label={t("nav.history")}
            tourId="history"
            shortcut={shortcutFor("HISTORY")}
            side={tipSide}
            compact={compact}
            count={state.history.length}
            active={activeSection === "HISTORY"}
            onClick={() => onNavigate("HISTORY")}
          />
        </NavGroup>

        <NavGroup label={t("nav.groupDiscover")} compact={compact}>
          <SidebarItem
            icon={Compass}
            label={t("nav.browse")}
            tourId="browse"
            shortcut={shortcutFor("BROWSE")}
            side={tipSide}
            compact={compact}
            active={activeSection === "BROWSE"}
            onClick={() => onNavigate("BROWSE")}
          />
          <SidebarItem
            icon={Newspaper}
            label={t("nu.title")}
            tourId="novelupdates"
            side={tipSide}
            compact={compact}
            active={activeSection === "NOVEL_UPDATES"}
            onClick={() => onNavigate("NOVEL_UPDATES")}
          />
          <SidebarItem
            icon={Puzzle}
            label={t("nav.extensions")}
            tourId="extensions"
            shortcut={shortcutFor("EXTENSIONS")}
            side={tipSide}
            compact={compact}
            buttonRef={extensionsButton}
            count={extensionUpdates > 0 ? extensionUpdates : installedCount}
            highlightCount={extensionUpdates > 0}
            active={activeSection === "EXTENSIONS"}
            onClick={() => onNavigate("EXTENSIONS")}
          />
        </NavGroup>

        {state.downloadQueue && (
          <NavGroup compact={compact}>
            <SidebarItem
              icon={Download}
              label={t("nav.downloads")}
              tourId="downloads"
              shortcut={shortcutFor("DOWNLOADS")}
              side={tipSide}
              compact={compact}
              count={state.downloadQueue.queued}
              alert={Boolean(state.downloadQueue.failed)}
              active={activeSection === "DOWNLOADS"}
              onClick={() => onNavigate("DOWNLOADS")}
            />
          </NavGroup>
        )}
      </nav>

      <AppUpdateButton update={appUpdate} variant={compact ? "sidebar-compact" : "sidebar"} />

      <TaskMenu
        state={state}
        fallbackFocus={extensionsButton}
        compact={compact}
        onOpenDownloads={() => onNavigate("DOWNLOADS")}
      />

      {/* Pinned footer: Settings plus the session switches */}
      <div className={cn("flex border-t border-border pt-2.5", compact ? "flex-col items-stretch gap-0.5" : "items-center gap-1")}>
        <div className={compact ? undefined : "min-w-0 flex-1"}>
          <SidebarItem
            icon={Settings}
            label={t("nav.settings")}
            tourId="settings"
            shortcut={shortcutFor("SETTINGS")}
            side={tipSide}
            compact={compact}
            active={activeSection === "SETTINGS"}
            onClick={() => onNavigate("SETTINGS")}
          />
        </div>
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

/** A titled run of sidebar items; compact mode shows a divider instead of the title. */
function NavGroup({
  label,
  compact,
  first = false,
  children,
}: {
  label?: string;
  compact: boolean;
  first?: boolean;
  children: ReactNode;
}) {
  return (
    <div role="group" aria-label={label} className={cn("flex flex-col gap-0.5", !first && "mt-3")}>
      {compact
        ? !first && <div aria-hidden className="mx-2 mb-1.5 h-px bg-border" />
        : label && (
            <div className="px-2.5 pb-1 text-caption font-semibold tracking-wide text-faint uppercase">{label}</div>
          )}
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
}: {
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
}) {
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
              ? "bg-selected font-medium text-foreground"
              : "text-muted-foreground hover:bg-highlight hover:text-foreground",
          )}
        >
          {active && (
            <span aria-hidden="true" className="absolute start-0 top-2 bottom-2 w-[3px] rounded-e-full bg-accent" />
          )}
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
