import {
  BellDot,
  BookOpen,
  Compass,
  Download,
  History,
  Keyboard,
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
import { useRef, type Ref } from "react";
import type { AppUpdate } from "../api/appUpdate";
import type { ReaderState, ViewName } from "../api/types";
import { useI18n } from "../i18n";
import { AppUpdateButton } from "./AppUpdateButton";
import { TaskMenu } from "./TaskMenu";

const MOD_KEY =
  typeof navigator !== "undefined" && /Mac|iPhone|iPad|iPod/i.test(navigator.platform || navigator.userAgent)
    ? "Cmd"
    : "Ctrl";

interface SidebarProps {
  state: ReaderState;
  appUpdate: AppUpdate;
  activeSection: ViewName;
  compact: boolean;
  onToggleCompact: () => void;
  onOpenShortcuts: () => void;
  onNavigate: (view: ViewName) => void;
  onToggleIncognito: () => void;
  onGoOnline: () => void;
}

export function Sidebar({
  state,
  appUpdate,
  activeSection,
  compact,
  onToggleCompact,
  onOpenShortcuts,
  onNavigate,
  onToggleIncognito,
  onGoOnline,
}: SidebarProps) {
  const { t } = useI18n();
  const extensionsButton = useRef<HTMLButtonElement>(null);
  const unreadUpdates = state.updates.filter((u) => !u.read && !u.locked).length;
  const installedCount = state.extensionRows.filter(
    (r) => r.status === "INSTALLED" || r.status === "UPDATE",
  ).length;
  const extensionUpdates = state.extensionRows.filter((r) => r.status === "UPDATE").length;

  return (
    <aside
      className={`flex h-full shrink-0 flex-col border-r border-[var(--border-hairline)] bg-[var(--bg-sidebar)] pb-3 transition-[width] duration-150 ${
        compact ? "w-[60px] px-2" : "w-[228px] px-3"
      }`}
    >
      {/* Brand header — native window drag region */}
      <div
        data-tauri-drag-region
        className={`flex h-[52px] shrink-0 items-center ${compact ? "justify-center" : "gap-2.5 px-1.5"}`}
      >
        <div
          data-tauri-drag-region
          className="flex h-7 w-7 shrink-0 items-center justify-center rounded-lg bg-[var(--accent-soft)] text-[var(--accent)]"
        >
          <BookOpen className="h-4 w-4 stroke-[2]" />
        </div>
        {!compact && (
          <>
            <span
              data-tauri-drag-region
              className="flex-1 text-[14px] font-semibold tracking-[-0.015em] text-[var(--text-primary)]"
            >
              {t("common.appName")}
            </span>
            <button
              type="button"
              title={t("nav.collapseSidebar")}
              aria-label={t("nav.collapseSidebar")}
              onClick={onToggleCompact}
              className="flex h-7 w-7 items-center justify-center rounded-lg text-[var(--text-muted)] transition-colors hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
            >
              <PanelLeftClose className="h-3.5 w-3.5" />
            </button>
          </>
        )}
      </div>

      {compact && (
        <button
          type="button"
          title={t("nav.expandSidebar")}
          aria-label={t("nav.expandSidebar")}
          onClick={onToggleCompact}
          className="mb-1 flex h-8 w-full items-center justify-center rounded-lg text-[var(--text-muted)] transition-colors hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
        >
          <PanelLeftOpen className="h-3.5 w-3.5" />
        </button>
      )}

      {/* Primary reading sections */}
      <nav aria-label={t("nav.primary")} className="mt-1 flex flex-col gap-0.5">
        <SidebarItem
          icon={Library}
          label={t("nav.library")}
          tourId="library"
          shortcut={`${MOD_KEY}+1`}
          compact={compact}
          count={state.library.length}
          active={activeSection === "LIBRARY"}
          onClick={() => onNavigate("LIBRARY")}
        />
        <SidebarItem
          icon={BellDot}
          label={t("nav.updates")}
          tourId="updates"
          shortcut={`${MOD_KEY}+2`}
          compact={compact}
          count={unreadUpdates}
          spinning={state.libraryUpdate != null}
          alert={state.updateIssues.some((i) => i.severity === "ERROR")}
          active={activeSection === "UPDATES"}
          onClick={() => onNavigate("UPDATES")}
        />
        {state.downloadQueue && (
          <SidebarItem
            icon={Download}
            label={t("nav.downloads")}
          tourId="downloads"
            shortcut={`${MOD_KEY}+3`}
            compact={compact}
            count={state.downloadQueue?.queued}
            alert={Boolean(state.downloadQueue?.failed)}
            active={activeSection === "DOWNLOADS"}
            onClick={() => onNavigate("DOWNLOADS")}
          />
        )}
        <SidebarItem
          icon={Compass}
          label={t("nav.browse")}
          tourId="browse"
          shortcut={state.downloadQueue ? `${MOD_KEY}+4` : `${MOD_KEY}+3`}
          compact={compact}
          active={activeSection === "BROWSE"}
          onClick={() => onNavigate("BROWSE")}
        />
        <SidebarItem
          icon={History}
          label={t("nav.history")}
          tourId="history"
          shortcut={state.downloadQueue ? `${MOD_KEY}+5` : `${MOD_KEY}+4`}
          compact={compact}
          count={state.history.length}
          active={activeSection === "HISTORY"}
          onClick={() => onNavigate("HISTORY")}
        />
        <SidebarItem
          icon={Newspaper}
          label={t("nu.title")}
          tourId="novelupdates"
          compact={compact}
          active={activeSection === "NOVEL_UPDATES"}
          onClick={() => onNavigate("NOVEL_UPDATES")}
        />
      </nav>

      <div className="flex-1" />

      {/* Offline status pill */}
      {state.offline && (
        <button
          type="button"
          onClick={onGoOnline}
          title={t("nav.offlineTitle")}
          aria-label={t("nav.offlineAria")}
          className={`mb-2.5 flex w-full items-center rounded-lg border border-[var(--warn)]/25 bg-[var(--warn-soft)] text-[12px] font-medium text-[var(--warn)] transition-colors hover:brightness-110 ${
            compact ? "h-9 justify-center px-0" : "gap-2 px-2.5 py-2 text-left"
          }`}
        >
          <WifiOff className="h-3.5 w-3.5 shrink-0" />
          {!compact && (
            <>
              <span className="flex-1">{t("nav.offline")}</span>
              <span className="text-[11px] opacity-80">{t("nav.goOnline")}</span>
            </>
          )}
        </button>
      )}

      <AppUpdateButton update={appUpdate} variant={compact ? "sidebar-compact" : "sidebar"} />

      <TaskMenu
        state={state}
        fallbackFocus={extensionsButton}
        compact={compact}
        onOpenDownloads={() => onNavigate("DOWNLOADS")}
      />

      {/* Footer sections */}
      <div className="flex flex-col gap-0.5 border-t border-[var(--border-hairline)] pt-2.5">
        <SidebarItem
          icon={VenetianMask}
          label={t("nav.incognito")}
          tourId="incognito"
          tooltip={
            state.historyRecording
              ? t("nav.incognitoOffTooltip")
              : t("nav.incognitoOnTooltip")
          }
          compact={compact}
          active={false}
          pressed={!state.historyRecording}
          onClick={onToggleIncognito}
        />
        <SidebarItem
          icon={Puzzle}
          label={t("nav.extensions")}
          tourId="extensions"
          shortcut={state.downloadQueue ? `${MOD_KEY}+6` : `${MOD_KEY}+5`}
          compact={compact}
          buttonRef={extensionsButton}
          count={extensionUpdates > 0 ? extensionUpdates : installedCount}
          highlightCount={extensionUpdates > 0}
          active={activeSection === "EXTENSIONS"}
          onClick={() => onNavigate("EXTENSIONS")}
        />
        <SidebarItem
          icon={Settings}
          label={t("nav.settings")}
          tourId="settings"
          shortcut={state.downloadQueue ? `${MOD_KEY}+7` : `${MOD_KEY}+6`}
          compact={compact}
          active={activeSection === "SETTINGS"}
          onClick={() => onNavigate("SETTINGS")}
        />
        <SidebarItem
          icon={Keyboard}
          label={t("nav.shortcuts")}
          tourId="shortcuts"
          shortcut="?"
          compact={compact}
          active={false}
          onClick={onOpenShortcuts}
        />
      </div>
    </aside>
  );
}

function SidebarItem({
  icon: Icon,
  label,
  tourId,
  shortcut,
  tooltip = shortcut ? `${label} (${shortcut})` : label,
  compact,
  count,
  highlightCount = false,
  active,
  pressed,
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
  tooltip?: string;
  compact: boolean;
  count?: number;
  highlightCount?: boolean;
  active: boolean;
  /** Set for a switch instead of a section. */
  pressed?: boolean;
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
    <button
      ref={buttonRef}
      type="button"
      data-tour={`nav-${tourId}`}
      title={tooltip}
      aria-label={compact ? compactAriaLabel : undefined}
      aria-current={active ? "page" : undefined}
      role={pressed === undefined ? undefined : "switch"}
      aria-checked={pressed}
      onClick={onClick}
      className={`group relative flex h-9 w-full items-center rounded-lg text-[13px] transition-colors duration-75 ${
        compact ? "justify-center px-0" : "gap-2.5 px-2.5"
      } ${
        active
          ? "bg-[var(--row-active)] font-medium text-[var(--text-primary)]"
          : "text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
      }`}
    >
      {active && (
        <span
          aria-hidden="true"
          className="absolute left-0 top-2 bottom-2 w-[3px] rounded-r-full bg-[var(--accent)]"
        />
      )}
      <Icon
        className={`h-[17px] w-[17px] shrink-0 stroke-[1.75] transition-colors ${
          active || pressed ? "text-[var(--accent)]" : "text-[var(--text-secondary)] group-hover:text-[var(--text-primary)]"
        }`}
      />
      {!compact && (
        <>
          <span className="flex-1 truncate text-left">{label}</span>
          {pressed !== undefined && (
            <span className={`text-[11px] ${pressed ? "font-medium text-[var(--accent)]" : "text-[var(--text-muted)]"}`}>
              {pressed ? t("common.on") : t("common.off")}
            </span>
          )}
          {spinning && <RefreshCw className="h-3 w-3 animate-spin text-[var(--accent)]" aria-label={t("nav.updating")} />}
          {alert && !spinning && <span className="h-1.5 w-1.5 rounded-full bg-[var(--danger)]" aria-label={t("nav.issues")} />}
          {typeof count === "number" && count > 0 && (
            <span
              className={
                highlightCount
                  ? "rounded-full bg-[var(--accent)] px-1.5 py-0.2 text-[10px] font-semibold tabular-nums text-[var(--accent-fg)]"
                  : "text-[11px] tabular-nums text-[var(--text-muted)]"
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
          className={`absolute right-2 top-2 h-1.5 w-1.5 rounded-full ${
            alert ? "bg-[var(--danger)]" : "bg-[var(--accent)]"
          }`}
        />
      )}
    </button>
  );
}
