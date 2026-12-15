import { useCallback, useEffect, useState } from "react";
import {
  AlignCenter,
  AlignJustify,
  AlignLeft,
  AlignRight,
  BarChart3,
  BookOpen,
  Check,
  FolderOpen,
  HardDrive,
  Keyboard,
  Minus,
  Monitor,
  Moon,
  Plus,
  RefreshCw,
  Sparkles,
  Sun,
  Trash2,
  WifiOff,
} from "lucide-react";
import type {
  ColorTheme,
  LibraryUpdateSettings,
  MarkAsReadStrategy,
  ReaderColorTheme,
  ReaderFont,
  ReaderState,
  ReaderTextAlign,
  ThemeMode,
} from "../api/types";
import { clearCoverCache, getStorageInfo, openDataFolder, openExternalUrl, rpc, setCloseToTray, type StorageInfo } from "../api/client";
import { releaseNotesUrl, type AppUpdate } from "../api/appUpdate";
import { AppUpdateButton } from "../components/AppUpdateButton";
import { HeaderBar } from "../components/HeaderBar";
import { ToggleSwitch } from "../components/ToggleSwitch";
import { BackupSection } from "../components/BackupSection";
import { ReadAloudSection } from "../components/ReadAloudSection";
import { SettingRow } from "../components/SettingRow";
import { LibraryStatsModal } from "../components/LibraryStatsModal";
import { GuidedToursSection } from "../components/GuidedToursSection";
import { ConfirmDialog } from "../components/ConfirmDialog";
import { useToast } from "../components/Toast";
import { updateScopeSuffix } from "../utils/taskLog";
import { UPDATE_CHANNEL_INFO, UPDATE_CHANNELS, type UpdateChannel } from "../utils/appUpdateChannel";
import { READER_WIDTH_PX, useDesktopPrefs, type ReaderWidthPreset } from "../utils/desktopPrefs";

/** Swatches mirror Android :shared-ui Color.kt primary / secondary / surface colors. */
const PALETTES: {
  id: ColorTheme;
  label: string;
  darkDots: [string, string, string];
  lightDots: [string, string, string];
}[] = [
  { id: "DEFAULT", label: "Default", darkDots: ["#d0bcff", "#ccc2dc", "#efb8c8"], lightDots: ["#6650a4", "#625b71", "#7d5260"] },
  { id: "GRIMOIRE", label: "Grimoire", darkDots: ["#7cffb2", "#0b1610", "#a8f0c6"], lightDots: ["#006c44", "#3c6a52", "#8af8b8"] },
  { id: "OCEAN", label: "Ocean", darkDots: ["#82cfff", "#004c6c", "#cbc1ea"], lightDots: ["#00658e", "#4f616e", "#c4e7ff"] },
  { id: "SUNSET", label: "Sunset", darkDots: ["#ffb59a", "#872800", "#d9c68b"], lightDots: ["#b1400d", "#77574a", "#ffdbcd"] },
  { id: "FOREST", label: "Forest", darkDots: ["#8fd587", "#075213", "#a1ced3"], lightDots: ["#276a2a", "#53634f", "#aaf2a1"] },
  { id: "ROSE", label: "Rose", darkDots: ["#ffb1c5", "#8c0846", "#efbd94"], lightDots: ["#b3265d", "#74565f", "#ffd9e2"] },
  { id: "MIDNIGHT", label: "Midnight", darkDots: ["#bbc3ff", "#2333a1", "#ebb8cd"], lightDots: ["#3c4aba", "#5c5d72", "#dee0ff"] },
];

const INTERVALS: { hours: number; label: string }[] = [
  { hours: 1, label: "Every hour" },
  { hours: 3, label: "Every 3 hours" },
  { hours: 6, label: "Every 6 hours" },
  { hours: 12, label: "Every 12 hours" },
  { hours: 24, label: "Daily" },
  { hours: 48, label: "Every 2 days" },
  { hours: 168, label: "Weekly" },
];

const THEME_MODES: { id: ThemeMode; label: string; icon: typeof Sun }[] = [
  { id: "SYSTEM", label: "System", icon: Monitor },
  { id: "LIGHT", label: "Light", icon: Sun },
  { id: "DARK", label: "Dark", icon: Moon },
];

const READER_THEME_SWATCHES: { id: ReaderColorTheme; label: string; bg: string; fg: string }[] = [
  { id: "LIGHT", label: "Light", bg: "#ffffff", fg: "#1a1a1f" },
  { id: "SEPIA", label: "Sepia", bg: "#fbf0d9", fg: "#4a3728" },
  { id: "DARK", label: "Dark", bg: "#16161d", fg: "#d8dae6" },
  { id: "BLACK", label: "Black", bg: "#000000", fg: "#cccccc" },
];

export function SettingsView({
  state,
  appUpdate,
  resolvedDark,
  hostApi,
  onOpenShortcuts,
}: {
  state: ReaderState;
  appUpdate: AppUpdate;
  resolvedDark: boolean;
  hostApi: string | null;
  onOpenShortcuts: () => void;
}) {
  const { appearance } = state;
  const [desktopPrefs, updateDesktopPrefs] = useDesktopPrefs();
  const [showStats, setShowStats] = useState(false);

  return (
    <div className="flex h-full flex-col">
      <HeaderBar
        left={
          <h1 className="text-[15px] font-semibold tracking-[-0.015em]" data-tauri-drag-region>
            Settings
          </h1>
        }
      />

      <div className="flex-1 overflow-y-auto animate-view-enter">
        <div className="mx-auto flex max-w-[680px] flex-col gap-8 px-6 py-6">
          {/* Appearance */}
          <section>
            <h2 className="text-[11.5px] font-semibold uppercase tracking-wider text-[var(--accent)]">
              Appearance
            </h2>

            <div className="mt-4">
              <div className="text-[13.5px] font-medium text-[var(--text-primary)]">Theme</div>
              <div className="mt-2 inline-flex rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)] p-1">
                {THEME_MODES.map(({ id, label, icon: Icon }) => {
                  const active = appearance.themeMode === id;
                  return (
                    <button
                      key={id}
                      type="button"
                      onClick={() => void rpc("setThemeMode", { themeMode: id }).catch(() => {})}
                      className={`flex h-8 items-center gap-2 rounded-lg px-4 text-[13px] font-medium transition-colors duration-75 ${
                        active
                          ? "bg-[var(--bg-elevated)] text-[var(--text-primary)] shadow-xs"
                          : "text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                      }`}
                    >
                      <Icon className={`h-3.5 w-3.5 ${active ? "text-[var(--accent)]" : ""}`} />
                      {label}
                    </button>
                  );
                })}
              </div>
            </div>

            <div className="mt-5 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/60">
              <SettingRow
                title="Pure black dark mode"
                subtitle="Use true #000000 canvas and sidebar surfaces while in dark mode."
              >
                <ToggleSwitch
                  label="Pure black dark mode"
                  checked={desktopPrefs.amoledBlack}
                  onChange={(amoledBlack) => updateDesktopPrefs({ amoledBlack })}
                />
              </SettingRow>
            </div>

            <div className="mt-6">
              <div className="text-[13.5px] font-medium text-[var(--text-primary)]">
                Color palette
              </div>
              <p className="mt-0.5 text-[12px] text-[var(--text-secondary)]">
                Pick the palette and surface tint used across Grimoire.
              </p>

              <div className="mt-3 grid grid-cols-4 gap-2.5 sm:grid-cols-7">
                {PALETTES.map((p) => {
                  const active = appearance.colorTheme === p.id;
                  const dots = resolvedDark ? p.darkDots : p.lightDots;
                  return (
                    <button
                      key={p.id}
                      type="button"
                      aria-pressed={active}
                      onClick={() => void rpc("setColorTheme", { colorTheme: p.id }).catch(() => {})}
                      className={`relative flex flex-col items-center gap-2 rounded-xl border px-2 py-3 transition-all duration-100 ${
                        active
                          ? "border-[var(--accent)] bg-[var(--accent-soft)]"
                          : "border-[var(--border-hairline)] bg-[var(--bg-surface)]/60 hover:border-[var(--border-strong)]"
                      }`}
                    >
                      {active && (
                        <span className="absolute right-1.5 top-1.5 flex h-4 w-4 items-center justify-center rounded-full bg-[var(--accent)] text-[var(--accent-fg)]">
                          <Check className="h-2.5 w-2.5 stroke-[3]" />
                        </span>
                      )}
                      <div className="flex items-center -space-x-1.5 pt-0.5">
                        {dots.map((hex, idx) => (
                          <span
                            key={idx}
                            className="h-4 w-4 rounded-full ring-1 ring-black/25"
                            style={{ backgroundColor: hex }}
                          />
                        ))}
                      </div>
                      <span className="text-[11.5px] font-medium text-[var(--text-primary)]">
                        {p.label}
                      </span>
                    </button>
                  );
                })}
              </div>
            </div>
          </section>

          {/* Reader defaults */}
          <ReaderDefaultsSection state={state} />

          <ReadAloudSection state={state} />

          {/* Library updates */}
          <LibraryUpdatesSection state={state} />

          <BackupSection state={state} />

          {/* Network */}
          <section className="border-t border-[var(--border-hairline)] pt-6">
            <h2 className="text-[11.5px] font-semibold uppercase tracking-wider text-[var(--accent)]">
              Network
            </h2>

            <div className="mt-3 flex items-center justify-between gap-4 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/60 px-4 py-3.5">
              <div className="flex items-center gap-3">
                <WifiOff className="h-4 w-4 text-[var(--text-secondary)]" />
                <div>
                  <div className="text-[13.5px] font-medium text-[var(--text-primary)]">
                    Offline mode
                  </div>
                  <div className="text-[12px] text-[var(--text-secondary)]">
                    Disable source requests. Saved chapters and cached covers stay available.
                  </div>
                </div>
              </div>
              <ToggleSwitch
                label="Offline mode"
                checked={state.offline}
                onChange={(offline) => void rpc("offline", { offline }).catch(() => {})}
              />
            </div>
          </section>

          {/* Data & storage */}
          <DataStorageSection />

          <GuidedToursSection />

          {/* About, statistics & shortcuts */}
          <section className="border-t border-[var(--border-hairline)] pt-6 pb-4">
            <h2 className="text-[11.5px] font-semibold uppercase tracking-wider text-[var(--accent)]">
              About
            </h2>
            <div className="mt-3 divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/60">
              <div className="flex flex-wrap items-center justify-between gap-4 px-4 py-3.5">
                <div className="flex items-center gap-3">
                  <div className="flex h-9 w-9 shrink-0 items-center justify-center rounded-xl bg-[var(--accent-soft)] text-[var(--accent)]">
                    <BookOpen className="h-4 w-4" />
                  </div>
                  <div>
                    <div className="text-[13.5px] font-semibold text-[var(--text-primary)]">
                      Grimoire Desktop
                    </div>
                    <div className="select-text text-[12px] text-[var(--text-secondary)] tabular-nums">
                      {appUpdate.version ? `Version ${appUpdate.version}` : "Version unavailable"}
                      {hostApi ? ` · Extensions API ${hostApi}` : ""}
                    </div>
                  </div>
                </div>
                <div className="flex items-center gap-2">
                  <button
                    type="button"
                    onClick={() => setShowStats(true)}
                    className="inline-flex h-8 items-center gap-1.5 rounded-full border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3.5 text-[12px] font-medium text-[var(--text-primary)] transition-colors hover:border-[var(--accent)] hover:text-[var(--accent)]"
                  >
                    <BarChart3 className="h-3.5 w-3.5" />
                    Statistics
                  </button>
                  <button
                    type="button"
                    onClick={onOpenShortcuts}
                    className="inline-flex h-8 items-center gap-1.5 rounded-full border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3.5 text-[12px] font-medium text-[var(--text-primary)] transition-colors hover:border-[var(--accent)] hover:text-[var(--accent)]"
                  >
                    <Keyboard className="h-3.5 w-3.5" />
                    Shortcuts
                  </button>
                </div>
              </div>
              <AppUpdateRows
                update={appUpdate}
                offline={state.offline}
                autoCheck={desktopPrefs.autoCheckAppUpdates}
                onAutoCheckChange={(autoCheckAppUpdates) => updateDesktopPrefs({ autoCheckAppUpdates })}
                skippedVersion={desktopPrefs.skippedUpdateVersion}
                onSkippedVersionChange={(skippedUpdateVersion) => updateDesktopPrefs({ skippedUpdateVersion })}
                onChannelChange={(updateChannel) => updateDesktopPrefs({ updateChannel })}
              />
            </div>
          </section>
        </div>
      </div>

      {showStats && (
        <LibraryStatsModal
          state={state}
          includeLockedInTotals={desktopPrefs.includeLockedInTotals}
          onClose={() => setShowStats(false)}
        />
      )}
    </div>
  );
}

function AppUpdateRows({
  update,
  offline,
  autoCheck,
  onAutoCheckChange,
  skippedVersion,
  onSkippedVersionChange,
  onChannelChange,
}: {
  update: AppUpdate;
  offline: boolean;
  autoCheck: boolean;
  onAutoCheckChange: (on: boolean) => void;
  skippedVersion: string;
  onSkippedVersionChange: (version: string) => void;
  onChannelChange: (channel: UpdateChannel) => void;
}) {
  const next = update.availableVersion;
  const channelLabel = UPDATE_CHANNEL_INFO[update.channel].label;
  const skipped = Boolean(next) && next === skippedVersion;
  const status = (() => {
    if (!update.version) return "The installed version could not be read.";
    if (!update.canUpdate) return "This build was not installed from a release, so it cannot update itself.";
    if (update.error) return update.error;
    if (next && skipped) return `Version ${next} is available. You skipped it, so the sidebar doesn’t offer it.`;
    if (next) return `Version ${next} is ready to install.`;
    if (update.phase === "checking") return "Checking for updates…";
    if (offline) return "Turn off offline mode to check for updates.";
    if (update.phase === "current" && !update.channelPublished) {
      return `Nothing has been published on the ${channelLabel} channel yet.`;
    }
    if (update.phase === "current") return `You have the latest ${channelLabel} version.`;
    return `Updates come from the ${channelLabel} channel.`;
  })();

  return (
    <>
      <SettingRow
        title="App updates"
        subtitle={
          <span role="status" className={update.error ? "text-[var(--danger)]" : undefined}>
            {status}
          </span>
        }
      >
        <div className="flex shrink-0 items-center gap-2">
          {next && (
            <button
              type="button"
              onClick={() => void openExternalUrl(releaseNotesUrl(next)).catch(() => {})}
              className="h-8 rounded-full px-2.5 text-[12px] font-medium text-[var(--accent)] hover:underline"
            >
              What’s new
            </button>
          )}
          {next ? (
            <AppUpdateButton update={update} variant="pill" />
          ) : (
            <button
              type="button"
              disabled={!update.canUpdate || offline || update.phase === "checking"}
              onClick={() => void update.check()}
              className="inline-flex h-8 items-center gap-1.5 rounded-full border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3.5 text-[12px] font-medium text-[var(--text-primary)] transition-colors hover:border-[var(--accent)] hover:text-[var(--accent)] disabled:opacity-40"
            >
              <RefreshCw className={`h-3.5 w-3.5 ${update.phase === "checking" ? "animate-spin" : ""}`} />
              Check now
            </button>
          )}
        </div>
      </SettingRow>
      <SettingRow
        title="Update channel"
        subtitle={`${UPDATE_CHANNEL_INFO[update.channel].description} A steadier channel never installs an older version; it takes over once it catches up.`}
      >
        <div
          role="radiogroup"
          aria-label="Update channel"
          className="inline-flex shrink-0 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)] p-1"
        >
          {UPDATE_CHANNELS.map((channel) => {
            const active = update.channel === channel;
            return (
              <button
                key={channel}
                type="button"
                role="radio"
                aria-checked={active}
                disabled={update.phase === "downloading" || update.phase === "installing"}
                onClick={() => onChannelChange(channel)}
                className={`h-7 rounded-lg px-3 text-[12px] font-medium transition-colors disabled:opacity-50 ${
                  active
                    ? "bg-[var(--bg-elevated)] text-[var(--accent)] shadow-xs"
                    : "text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                }`}
              >
                {UPDATE_CHANNEL_INFO[channel].label}
              </button>
            );
          })}
        </div>
      </SettingRow>
      {skippedVersion && (
        <SettingRow
          title="Skipped version"
          subtitle={`Version ${skippedVersion} is not offered in the sidebar. Newer versions still are.`}
        >
          <button
            type="button"
            onClick={() => onSkippedVersionChange("")}
            className="inline-flex h-8 shrink-0 items-center rounded-full border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3.5 text-[12px] font-medium text-[var(--text-primary)] transition-colors hover:border-[var(--accent)] hover:text-[var(--accent)]"
          >
            Offer it again
          </button>
        </SettingRow>
      )}
      <SettingRow
        title="Check for app updates automatically"
        subtitle="Looks shortly after launch and every 6 hours. Nothing installs until you choose to."
      >
        <ToggleSwitch
          label="Check for app updates automatically"
          checked={autoCheck}
          onChange={onAutoCheckChange}
        />
      </SettingRow>
    </>
  );
}

function formatBytes(bytes: number): string {
  if (bytes <= 0) return "0 B";
  const units = ["B", "KB", "MB", "GB", "TB"];
  let idx = 0;
  let value = bytes;
  while (value >= 1024 && idx < units.length - 1) {
    value /= 1024;
    idx++;
  }
  return `${value >= 10 || idx === 0 ? Math.round(value) : value.toFixed(1)} ${units[idx]}`;
}

function DataStorageSection() {
  const { showToast } = useToast();
  const [info, setInfo] = useState<StorageInfo | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [clearing, setClearing] = useState(false);
  const [confirmClearCache, setConfirmClearCache] = useState(false);

  const refresh = useCallback(() => {
    setLoading(true);
    setLoadError(null);
    getStorageInfo()
      .then((res) => {
        setInfo(res);
        setLoadError(null);
      })
      .catch((err) => {
        setLoadError(err instanceof Error ? err.message : String(err || "Could not read storage usage."));
      })
      .finally(() => setLoading(false));
  }, []);

  useEffect(() => {
    refresh();
  }, [refresh]);

  const handleClearCache = () => {
    setClearing(true);
    clearCoverCache()
      .then((res) => {
        setInfo(res);
        setLoadError(null);
        showToast("Cover cache cleared", "success");
      })
      .catch((err) => {
        showToast(err instanceof Error ? err.message : "Could not clear cover cache", "error");
      })
      .finally(() => setClearing(false));
  };

  const total = info?.totalBytes ?? 0;
  const dbPct = total > 0 && info ? (info.databaseBytes / total) * 100 : 0;
  const cachePct = total > 0 && info ? (info.coverCacheBytes / total) * 100 : 0;
  const extPct = total > 0 && info ? (info.extensionsBytes / total) * 100 : 0;

  return (
    <section className="border-t border-[var(--border-hairline)] pt-6">
      <div className="flex items-center justify-between">
        <h2 className="text-[11.5px] font-semibold uppercase tracking-wider text-[var(--accent)]">
          Data & storage
        </h2>
        <button
          type="button"
          disabled={loading}
          onClick={refresh}
          title="Recalculate storage usage"
          aria-label="Recalculate storage usage"
          className="inline-flex items-center gap-1 rounded-md px-2 py-0.5 text-[11.5px] text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-40"
        >
          <RefreshCw className={`h-3 w-3 ${loading ? "animate-spin" : ""}`} />
          Refresh
        </button>
      </div>

      <div className="mt-3 divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/60">
        <div className="px-4 py-3.5">
          <div className="flex items-center justify-between text-[13px]">
            <span className="inline-flex items-center gap-2 font-medium text-[var(--text-primary)]">
              <HardDrive className="h-4 w-4 text-[var(--accent)]" />
              Local storage used
            </span>
            <span className="font-semibold tabular-nums text-[var(--text-primary)]">
              {info ? formatBytes(info.totalBytes) : loadError ? "Unavailable" : "…"}
            </span>
          </div>

          {loadError && !info && (
            <div role="alert" className="mt-2 flex items-center justify-between gap-2 text-[12px] text-[var(--danger)]">
              <span className="min-w-0 flex-1">{loadError}</span>
              <button
                type="button"
                onClick={refresh}
                className="shrink-0 font-medium text-[var(--accent)] hover:underline"
              >
                Retry
              </button>
            </div>
          )}

          {info && (
            <>
              <div className="mt-2.5 flex h-2 w-full overflow-hidden rounded-full bg-[var(--bg-elevated)]">
                {dbPct > 0 && (
                  <div
                    style={{ width: `${dbPct}%`, backgroundColor: "var(--accent)" }}
                    title={`Library database: ${formatBytes(info.databaseBytes)}`}
                  />
                )}
                {cachePct > 0 && (
                  <div
                    style={{ width: `${cachePct}%`, backgroundColor: "var(--premium-gold)" }}
                    title={`Cover cache: ${formatBytes(info.coverCacheBytes)}`}
                  />
                )}
                {extPct > 0 && (
                  <div
                    style={{ width: `${extPct}%`, backgroundColor: "var(--chart-extensions)" }}
                    title={`Extensions: ${formatBytes(info.extensionsBytes)}`}
                  />
                )}
              </div>

              <div className="mt-2.5 flex flex-wrap gap-x-4 gap-y-1 text-[11.5px] text-[var(--text-secondary)]">
                <span className="inline-flex items-center gap-1.5">
                  <span className="h-2 w-2 rounded-full bg-[var(--accent)]" />
                  Database: <strong className="font-medium tabular-nums text-[var(--text-primary)]">{formatBytes(info.databaseBytes)}</strong>
                </span>
                <span className="inline-flex items-center gap-1.5">
                  <span className="h-2 w-2 rounded-full bg-[var(--premium-gold)]" />
                  Cover cache: <strong className="font-medium tabular-nums text-[var(--text-primary)]">{formatBytes(info.coverCacheBytes)}</strong>
                </span>
                <span className="inline-flex items-center gap-1.5">
                  <span className="h-2 w-2 rounded-full" style={{ backgroundColor: "var(--chart-extensions)" }} />
                  Extensions: <strong className="font-medium tabular-nums text-[var(--text-primary)]">{formatBytes(info.extensionsBytes)}</strong>
                </span>
              </div>

              <div className="mt-2 select-text truncate font-mono text-[11px] text-[var(--text-muted)]" title={info.dataDir}>
                {info.dataDir}
              </div>
            </>
          )}
        </div>

        <SettingRow
          title="Clear cover cache"
          subtitle={
            info
              ? `${info.coverCacheFiles.toLocaleString()} cached files (${formatBytes(info.coverCacheBytes)}). Covers re-download online; downloaded chapter illustrations stay preserved.`
              : "Remove cached cover thumbnails while keeping downloaded chapter illustrations."
          }
        >
          <button
            type="button"
            disabled={clearing || !info || info.coverCacheBytes === 0}
            onClick={() => setConfirmClearCache(true)}
            className="inline-flex h-8 items-center gap-1.5 rounded-full border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3.5 text-[12px] font-medium text-[var(--text-primary)] transition-colors hover:border-[var(--danger)] hover:text-[var(--danger)] disabled:opacity-40"
          >
            <Trash2 className="h-3.5 w-3.5" />
            {clearing ? "Clearing…" : "Clear cache"}
          </button>
        </SettingRow>

        <SettingRow
          title="Data folder"
          subtitle="Open the folder containing your SQLite library, backups, and installed extensions."
        >
          <button
            type="button"
            disabled={!info}
            onClick={() => void openDataFolder().catch(() => {})}
            className="inline-flex h-8 items-center gap-1.5 rounded-full border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3.5 text-[12px] font-medium text-[var(--text-primary)] transition-colors hover:border-[var(--accent)] hover:text-[var(--accent)] disabled:opacity-40"
          >
            <FolderOpen className="h-3.5 w-3.5" />
            Open folder
          </button>
        </SettingRow>
      </div>

      {confirmClearCache && (
        <ConfirmDialog
          title="Clear cached covers?"
          message="Cached cover thumbnails will be removed and re-downloaded automatically when online. Illustrations used by downloaded chapters stay preserved."
          confirmLabel="Clear cache"
          onCancel={() => setConfirmClearCache(false)}
          onConfirm={() => {
            setConfirmClearCache(false);
            handleClearCache();
          }}
        />
      )}
    </section>
  );
}

function ReaderDefaultsSection({ state }: { state: ReaderState }) {
  const settings = state.readerSettings;
  const [desktopPrefs, updateDesktopPrefs] = useDesktopPrefs();
  const patch = (change: Record<string, unknown>) =>
    void rpc("setReaderSettings", change).catch(() => {});

  return (
    <section className="border-t border-[var(--border-hairline)] pt-6">
      <h2 className="text-[11.5px] font-semibold uppercase tracking-wider text-[var(--accent)]">
        Reader defaults
      </h2>
      <p className="mt-1 text-[12px] text-[var(--text-secondary)]">
        Synced in Android-compatible backups where supported.
      </p>

      <div className="mt-3 divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/60">
        <SettingRow title="Reader theme" subtitle="Auto follows the app light or dark theme.">
          <div className="flex items-center gap-1.5">
            <button
              type="button"
              aria-pressed={settings.colorTheme === null}
              onClick={() => patch({ colorTheme: "" })}
              className={`h-7 rounded-lg border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-2.5 text-[11.5px] font-medium ${
                settings.colorTheme === null ? "ring-2 ring-[var(--accent)]" : ""
              }`}
            >
              Auto
            </button>
            {READER_THEME_SWATCHES.map((t) => (
              <button
                key={t.id}
                type="button"
                aria-pressed={settings.colorTheme === t.id}
                onClick={() => patch({ colorTheme: t.id })}
                style={{ backgroundColor: t.bg, color: t.fg }}
                className={`h-7 rounded-lg border border-black/15 px-2.5 text-[11.5px] font-medium ${
                  settings.colorTheme === t.id ? "ring-2 ring-[var(--accent)]" : ""
                }`}
              >
                {t.label}
              </button>
            ))}
          </div>
        </SettingRow>

        <SettingRow title="Typeface" subtitle="Font family used for chapter prose.">
          <div className="inline-flex rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-elevated)] p-0.5">
            {(
              [
                ["DEFAULT", "Sans"],
                ["SERIF", "Serif"],
                ["MONOSPACE", "Mono"],
              ] as [ReaderFont, string][]
            ).map(([f, label]) => (
              <button
                key={f}
                type="button"
                aria-pressed={settings.font === f}
                onClick={() => patch({ font: f })}
                className={`h-7 rounded-md px-3 text-[12px] font-medium transition-colors ${
                  settings.font === f
                    ? "bg-[var(--accent-soft)] text-[var(--accent)]"
                    : "text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                }`}
              >
                {label}
              </button>
            ))}
          </div>
        </SettingRow>

        <SettingRow title="Reading width" subtitle="Maximum line measure on wide monitors.">
          <div className="inline-flex rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-elevated)] p-0.5">
            {(Object.keys(READER_WIDTH_PX) as ReaderWidthPreset[]).map((preset) => (
              <button
                key={preset}
                type="button"
                aria-pressed={desktopPrefs.readerWidth === preset}
                onClick={() => updateDesktopPrefs({ readerWidth: preset })}
                className={`h-7 rounded-md px-2.5 text-[12px] font-medium transition-colors ${
                  desktopPrefs.readerWidth === preset
                    ? "bg-[var(--accent-soft)] text-[var(--accent)]"
                    : "text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                }`}
              >
                {READER_WIDTH_PX[preset].label}
              </button>
            ))}
          </div>
        </SettingRow>

        <SettingRow title="Default alignment" subtitle="Used unless a novel has its own alignment.">
          <div className="inline-flex items-center gap-1">
            {(
              [
                ["AUTO", "Auto", null],
                ["LEFT", "Left", AlignLeft],
                ["CENTER", "Center", AlignCenter],
                ["RIGHT", "Right", AlignRight],
                ["JUSTIFY", "Justify", AlignJustify],
              ] as const
            ).map(([a, label, Icon]) => (
              <button
                key={a}
                type="button"
                title={label}
                aria-label={label}
                aria-pressed={settings.textAlign === a}
                onClick={() => patch({ textAlign: a as ReaderTextAlign })}
                className={`flex h-7 items-center justify-center rounded-lg border px-2 text-[11.5px] font-medium transition-colors ${
                  settings.textAlign === a
                    ? "border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]"
                    : "border-[var(--border-hairline)] bg-[var(--bg-elevated)] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                }`}
              >
                {Icon ? <Icon className="h-3.5 w-3.5" /> : label}
              </button>
            ))}
          </div>
        </SettingRow>

        <SettingRow title="Font size" subtitle="Default reading text size (12–32px).">
          <InlineStepper
            label="Font size"
            value={`${settings.fontSize}px`}
            onDec={() => patch({ fontSize: Math.max(12, settings.fontSize - 1) })}
            onInc={() => patch({ fontSize: Math.min(32, settings.fontSize + 1) })}
          />
        </SettingRow>

        <SettingRow title="Line height" subtitle="Vertical rhythm between lines (1.0–3.0).">
          <InlineStepper
            label="Line height"
            value={(settings.lineHeightTimes10 / 10).toFixed(1)}
            onDec={() => patch({ lineHeightTimes10: Math.max(10, settings.lineHeightTimes10 - 1) })}
            onInc={() => patch({ lineHeightTimes10: Math.min(30, settings.lineHeightTimes10 + 1) })}
          />
        </SettingRow>

        <SettingRow title="Paragraph gap" subtitle="Space between paragraphs (0–32px).">
          <InlineStepper
            label="Paragraph gap"
            value={`${settings.paragraphSpacing}px`}
            onDec={() => patch({ paragraphSpacing: Math.max(0, settings.paragraphSpacing - 2) })}
            onInc={() => patch({ paragraphSpacing: Math.min(32, settings.paragraphSpacing + 2) })}
          />
        </SettingRow>

        <SettingRow
          title="Auto mark as read"
          subtitle="When scrolling automatically marks the current chapter read."
        >
          <select
            aria-label="Auto mark as read strategy"
            value={settings.markAsReadStrategy}
            onChange={(e) => patch({ markAsReadStrategy: e.target.value as MarkAsReadStrategy })}
            className="h-8 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-2 text-[12.5px] text-[var(--text-primary)]"
          >
            <option value="PARAGRAPHS_FROM_END">Near end (paragraphs)</option>
            <option value="PERCENT">Percent scrolled</option>
            <option value="AT_END">At very end</option>
          </select>
        </SettingRow>

        {settings.markAsReadStrategy === "PARAGRAPHS_FROM_END" && (
          <SettingRow
            title="Paragraphs from end"
            subtitle="Marks read once within this many paragraphs of the bottom."
          >
            <InlineStepper
              label="Paragraphs from end"
              value={String(settings.markAsReadParagraphsFromEnd)}
              onDec={() =>
                patch({ markAsReadParagraphsFromEnd: Math.max(0, settings.markAsReadParagraphsFromEnd - 1) })
              }
              onInc={() =>
                patch({ markAsReadParagraphsFromEnd: Math.min(20, settings.markAsReadParagraphsFromEnd + 1) })
              }
            />
          </SettingRow>
        )}

        {settings.markAsReadStrategy === "PERCENT" && (
          <SettingRow title="Read threshold" subtitle="Scroll percentage required to mark read.">
            <InlineStepper
              label="Read threshold"
              value={`${settings.markAsReadThreshold}%`}
              onDec={() => patch({ markAsReadThreshold: Math.max(50, settings.markAsReadThreshold - 5) })}
              onInc={() => patch({ markAsReadThreshold: Math.min(100, settings.markAsReadThreshold + 5) })}
            />
          </SettingRow>
        )}

        <SettingRow
          title="Hide inline images"
          subtitle="Keep chapter illustrations hidden until you click to reveal them."
        >
          <ToggleSwitch
            label="Hide inline images"
            checked={settings.hideInlineImages}
            onChange={(hideInlineImages) => patch({ hideInlineImages })}
          />
        </SettingRow>

        <SettingRow
          title={
            <span className="inline-flex items-center gap-1.5">
              <Sparkles className="h-3.5 w-3.5 text-[var(--accent)]" />
              Grimoire word shimmer
            </span>
          }
          subtitle="Highlight occurrences of “grimoire” in chapter prose with an emerald wave."
        >
          <ToggleSwitch
            label="Grimoire word shimmer"
            checked={settings.grimoireEasterEgg}
            onChange={(grimoireEasterEgg) => patch({ grimoireEasterEgg })}
          />
        </SettingRow>
      </div>
    </section>
  );
}

function InlineStepper({
  label,
  value,
  onDec,
  onInc,
}: {
  label: string;
  value: string;
  onDec: () => void;
  onInc: () => void;
}) {
  return (
    <div className="flex items-center gap-1.5">
      <button
        type="button"
        aria-label={`Decrease ${label}`}
        onClick={onDec}
        className="flex h-7 w-7 items-center justify-center rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)] hover:bg-[var(--bg-surface-hover)]"
      >
        <Minus className="h-3 w-3" />
      </button>
      <span className="w-12 text-center text-[12.5px] font-medium tabular-nums">{value}</span>
      <button
        type="button"
        aria-label={`Increase ${label}`}
        onClick={onInc}
        className="flex h-7 w-7 items-center justify-center rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)] hover:bg-[var(--bg-surface-hover)]"
      >
        <Plus className="h-3 w-3" />
      </button>
    </div>
  );
}

/** On the hour, plus the stored time when it is not. Times show in the system's format. */
function preferredTimes(current: number | null): { minutes: number; label: string }[] {
  const minutes = Array.from({ length: 24 }, (_, hour) => hour * 60);
  if (current != null && !minutes.includes(current)) minutes.push(current);
  return minutes
    .sort((a, b) => a - b)
    .map((m) => ({
      minutes: m,
      label: new Date(2000, 0, 1, Math.floor(m / 60), m % 60).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" }),
    }));
}

function LibraryUpdatesSection({ state }: { state: ReaderState }) {
  const [desktopPrefs, updateDesktopPrefs] = useDesktopPrefs();
  const { showToast } = useToast();
  const [switchingTray, setSwitchingTray] = useState(false);
  const toggleTray = async (closeToTray: boolean) => {
    if (switchingTray) return;
    setSwitchingTray(true);
    try {
      await setCloseToTray(closeToTray);
      updateDesktopPrefs({ closeToTray });
    } catch (err) {
      void setCloseToTray(false).catch(() => {});
      showToast(typeof err === "string" ? err : "The system tray is not available.", "error");
    } finally {
      setSwitchingTray(false);
    }
  };
  const settings = state.libraryUpdateSettings;
  const save = (change: Partial<Omit<LibraryUpdateSettings, "nextAt">>) =>
    void rpc("setLibraryUpdateSettings", change).catch(() => {});
  const intervals = INTERVALS.some((i) => i.hours === settings.intervalHours)
    ? INTERVALS
    : [...INTERVALS, { hours: settings.intervalHours, label: `Every ${settings.intervalHours} hours` }];

  return (
    <section className="border-t border-[var(--border-hairline)] pt-6">
      <h2 className="text-[11.5px] font-semibold uppercase tracking-wider text-[var(--accent)]">
        Library updates
      </h2>
      <p className="mt-1 text-[12px] text-[var(--text-secondary)]">
        Checks run while Grimoire is open or in the system tray. A missed scheduled update runs shortly after the next launch.
      </p>

      <div className="mt-3 divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/60">
        <SettingRow title="Check on launch" subtitle="Update the library a few seconds after Grimoire starts.">
          <ToggleSwitch label="Check on launch" checked={settings.updateOnLaunch} onChange={(v) => save({ updateOnLaunch: v })} />
        </SettingRow>
        <SettingRow title="Automatic updates" subtitle="Update the library again on a schedule.">
          <ToggleSwitch label="Automatic updates" checked={settings.autoUpdate} onChange={(v) => save({ autoUpdate: v })} />
        </SettingRow>
        {settings.autoUpdate && (
          <>
            <SettingRow
              title="Frequency"
              subtitle={
                settings.preferredMinutes == null
                  ? "Counted from the later of the last completed whole-library update or the last automatic attempt. Category updates don't move it."
                  : "Lined up with the preferred time below. Category updates don't move it."
              }
            >
              <select
                aria-label="Automatic update frequency"
                value={settings.intervalHours}
                onChange={(e) => save({ intervalHours: Number(e.target.value) })}
                className="h-8 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-2 text-[12.5px] text-[var(--text-primary)]"
              >
                {intervals.map((i) => (
                  <option key={i.hours} value={i.hours}>
                    {i.label}
                  </option>
                ))}
              </select>
            </SettingRow>
            <SettingRow
              title="Preferred time"
              subtitle={
                settings.preferredMinutes == null
                  ? "Scheduled updates run as soon as they are due."
                  : settings.intervalHours < 24
                    ? "Scheduled updates repeat from this time of day."
                    : "Scheduled updates run at this time of day."
              }
            >
              <select
                aria-label="Preferred update time"
                value={settings.preferredMinutes ?? ""}
                onChange={(e) => save({ preferredMinutes: e.target.value === "" ? null : Number(e.target.value) })}
                className="h-8 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-2 text-[12.5px] text-[var(--text-primary)]"
              >
                <option value="">Any time</option>
                {preferredTimes(settings.preferredMinutes).map((t) => (
                  <option key={t.minutes} value={t.minutes}>
                    {t.label}
                  </option>
                ))}
              </select>
            </SettingRow>
          </>
        )}
        <SettingRow title="Skip completed novels" subtitle="Novels marked completed are not checked.">
          <ToggleSwitch label="Skip completed novels" checked={settings.skipCompleted} onChange={(v) => save({ skipCompleted: v })} />
        </SettingRow>
        <SettingRow
          title="Parallel checks"
          subtitle="Novels checked at once. Each source still gets one request at a time."
        >
          <div role="group" aria-label="Parallel checks" className="inline-flex items-center gap-1">
            {[1, 2, 4, 6, 8].map((n) => {
              const selected = settings.concurrency === n;
              return (
                <button
                  key={n}
                  type="button"
                  aria-pressed={selected}
                  aria-label={`${n} at once`}
                  onClick={() => save({ concurrency: n })}
                  className={`h-7 w-7 rounded-lg border text-[12px] tabular-nums transition-colors ${
                    selected
                      ? "border-[var(--accent)] bg-[var(--accent-soft)] font-bold text-[var(--accent)] underline underline-offset-2"
                      : "border-transparent font-medium text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
                  }`}
                >
                  {n}
                </button>
              );
            })}
          </div>
        </SettingRow>
        <SettingRow
          title="Keep running in system tray when closed"
          subtitle="Closing the window hides it, so scheduled updates and new-chapter notifications continue. Quit from the tray icon."
        >
          <ToggleSwitch
            label="Keep running in system tray when closed"
            checked={desktopPrefs.closeToTray}
            onChange={(on) => void toggleTray(on)}
          />
        </SettingRow>
      </div>

      {(state.lastLibraryUpdate || settings.nextAt != null) && (
        <div className="mt-2.5 flex flex-wrap items-center gap-x-3 gap-y-1 text-[12px] text-[var(--text-muted)]">
          {state.lastLibraryUpdate && (
            <span className="inline-flex items-center gap-1.5">
              <RefreshCw className="h-3 w-3" />
              Last update{updateScopeSuffix(state.lastLibraryUpdate)}{" "}
              {new Date(state.lastLibraryUpdate.finishedAt).toLocaleString()} ·{" "}
              {state.lastLibraryUpdate.newChapters} new
              {state.lastLibraryUpdate.errors > 0 ? ` · ${state.lastLibraryUpdate.errors} failed` : ""}
              {state.lastLibraryUpdate.failed ? " · failed" : state.lastLibraryUpdate.cancelled ? " · cancelled" : ""}
            </span>
          )}
          {settings.nextAt != null && settings.nextAt > Date.now() && (
            <span>Next {new Date(settings.nextAt).toLocaleString()}</span>
          )}
        </div>
      )}
    </section>
  );
}
