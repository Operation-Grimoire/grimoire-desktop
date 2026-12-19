import { useCallback, useEffect, useRef, useState } from "react";
import { Tabs, TabsContent, TabsList, TabsTrigger } from "@/components/ui/tabs";
import { OptionSelect } from "../components/OptionSelect";
import {
  AlignCenter,
  AlignJustify,
  AlignLeft,
  AlignRight,
  ArchiveRestore,
  AudioLines,
  BarChart3,
  BookOpen,
  BookOpenText,
  Check,
  FolderOpen,
  HardDrive,
  Github,
  ShieldCheck,
  Info,
  Keyboard,
  LifeBuoy,
  Minus,
  Monitor,
  Moon,
  Palette,
  Plus,
  RefreshCw,
  Sparkles,
  Sun,
  Trash2,
  UserRound,
  Wifi,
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
import { PrivacySection, GitHubSection } from "../components/SystemSettings";
import { BackupSection } from "../components/BackupSection";
import { CloudAccountSection } from "../components/CloudAccountSection";
import { ReadAloudSection } from "../components/ReadAloudSection";
import { SettingRow } from "../components/SettingRow";
import { LibraryStatsModal } from "../components/LibraryStatsModal";
import { GuidedToursSection } from "../components/GuidedToursSection";
import { ConfirmDialog } from "../components/ConfirmDialog";
import { useToast } from "../components/Toast";
import { updateScopeSuffix } from "../utils/taskLog";
import { UPDATE_CHANNEL_INFO, UPDATE_CHANNELS, type UpdateChannel } from "../utils/appUpdateChannel";
import { READER_WIDTH_PX, useDesktopPrefs, type ReaderWidthPreset } from "../utils/desktopPrefs";
import { AppLanguageSelect } from "../components/AppLanguageSelect";
import { t as translate, useI18n, type MessageKey, type Translate } from "../i18n";

/** Swatches mirror Android :shared-ui Color.kt primary / secondary / surface colors. */
const PALETTES: {
  id: ColorTheme;
  label: MessageKey;
  darkDots: [string, string, string];
  lightDots: [string, string, string];
}[] = [
  { id: "DEFAULT", label: "palette.default", darkDots: ["#d0bcff", "#ccc2dc", "#efb8c8"], lightDots: ["#6650a4", "#625b71", "#7d5260"] },
  { id: "GRIMOIRE", label: "palette.grimoire", darkDots: ["#7cffb2", "#0b1610", "#a8f0c6"], lightDots: ["#006c44", "#3c6a52", "#8af8b8"] },
  { id: "OCEAN", label: "palette.ocean", darkDots: ["#82cfff", "#004c6c", "#cbc1ea"], lightDots: ["#00658e", "#4f616e", "#c4e7ff"] },
  { id: "SUNSET", label: "palette.sunset", darkDots: ["#ffb59a", "#872800", "#d9c68b"], lightDots: ["#b1400d", "#77574a", "#ffdbcd"] },
  { id: "FOREST", label: "palette.forest", darkDots: ["#8fd587", "#075213", "#a1ced3"], lightDots: ["#276a2a", "#53634f", "#aaf2a1"] },
  { id: "ROSE", label: "palette.rose", darkDots: ["#ffb1c5", "#8c0846", "#efbd94"], lightDots: ["#b3265d", "#74565f", "#ffd9e2"] },
  { id: "MIDNIGHT", label: "palette.midnight", darkDots: ["#bbc3ff", "#2333a1", "#ebb8cd"], lightDots: ["#3c4aba", "#5c5d72", "#dee0ff"] },
];

export type SettingsSectionId =
  | "account"
  | "appearance"
  | "reader"
  | "readAloud"
  | "library"
  | "backup"
  | "privacy"
  | "github"
  | "network"
  | "storage"
  | "tours"
  | "about";

/** The Settings side nav, in order. Account & sync appears only when a cloud account is configured. */
const SETTINGS_SECTIONS: { id: SettingsSectionId; label: MessageKey; icon: typeof Sun }[] = [
  { id: "account", label: "cloud.title", icon: UserRound },
  { id: "appearance", label: "settings.appearance", icon: Palette },
  { id: "reader", label: "settings.readerDefaults", icon: BookOpenText },
  { id: "readAloud", label: "readAloud.title", icon: AudioLines },
  { id: "library", label: "settings.libraryUpdates", icon: RefreshCw },
  { id: "backup", label: "backup.title", icon: ArchiveRestore },
  { id: "privacy", label: "privacy.title", icon: ShieldCheck },
  { id: "github", label: "github.title", icon: Github },
  { id: "network", label: "settings.network", icon: Wifi },
  { id: "storage", label: "settings.dataStorage", icon: HardDrive },
  { id: "tours", label: "tours.section", icon: LifeBuoy },
  { id: "about", label: "settings.about", icon: Info },
];

/** The section left open, so coming back to Settings returns to it. */
let lastSection: SettingsSectionId = "appearance";
/** Highest one-shot menu section request already consumed, so remounting never replays it. */
let lastConsumedRequestSeq = 0;

export function resolveRequestedSettingsSection(
  requested: { section: SettingsSectionId; seq: number } | null | undefined,
  savedSection: SettingsSectionId,
  consumedSeq: number,
): { section: SettingsSectionId; nextConsumedSeq: number; consumed: boolean } {
  if (requested && requested.seq > consumedSeq) {
    return { section: requested.section, nextConsumedSeq: requested.seq, consumed: true };
  }
  return { section: savedSection, nextConsumedSeq: consumedSeq, consumed: false };
}

const INTERVAL_HOURS = [1, 3, 6, 12, 24, 48, 168];

function intervalLabel(hours: number, t: Translate): string {
  if (hours === 24) return t("settings.daily");
  if (hours === 48) return t("settings.everyTwoDays");
  if (hours === 168) return t("settings.weekly");
  return t("settings.everyHours", { count: hours });
}

const THEME_MODES: { id: ThemeMode; label: MessageKey; icon: typeof Sun }[] = [
  { id: "SYSTEM", label: "theme.system", icon: Monitor },
  { id: "LIGHT", label: "theme.light", icon: Sun },
  { id: "DARK", label: "theme.dark", icon: Moon },
];

const READER_THEME_SWATCHES: { id: ReaderColorTheme; label: MessageKey; bg: string; fg: string }[] = [
  { id: "LIGHT", label: "settings.readerLight", bg: "#ffffff", fg: "#1a1a1f" },
  { id: "SEPIA", label: "settings.readerSepia", bg: "#fbf0d9", fg: "#4a3728" },
  { id: "DARK", label: "settings.readerDark", bg: "#16161d", fg: "#d8dae6" },
  { id: "BLACK", label: "settings.readerBlack", bg: "#000000", fg: "#cccccc" },
];

export function SettingsView({
  state,
  appUpdate,
  resolvedDark,
  hostApi,
  onOpenShortcuts,
  requestedSection,
  onConsumeRequestedSection,
}: {
  state: ReaderState;
  appUpdate: AppUpdate;
  resolvedDark: boolean;
  hostApi: string | null;
  onOpenShortcuts: () => void;
  requestedSection?: { section: SettingsSectionId; seq: number } | null;
  onConsumeRequestedSection?: () => void;
}) {
  const { t } = useI18n();
  const { appearance } = state;
  const [desktopPrefs, updateDesktopPrefs] = useDesktopPrefs();
  const [showStats, setShowStats] = useState(false);
  const [activeSection, setActiveSection] = useState<SettingsSectionId>(
    () => resolveRequestedSettingsSection(requestedSection, lastSection, lastConsumedRequestSeq).section,
  );
  const paneRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const resolved = resolveRequestedSettingsSection(
      requestedSection,
      lastSection,
      lastConsumedRequestSeq,
    );
    if (!resolved.consumed) return;
    lastConsumedRequestSeq = resolved.nextConsumedSeq;
    lastSection = resolved.section;
    setActiveSection(resolved.section);
    paneRef.current?.scrollTo({ top: 0 });
    onConsumeRequestedSection?.();
  }, [requestedSection, onConsumeRequestedSection]);

  // An account switch needs an answer; its dialog lives in the Account & sync section, so open it.
  const mismatchId = state.cloud?.accountMismatch?.id;
  useEffect(() => {
    if (mismatchId) setActiveSection("account");
  }, [mismatchId]);

  const sections = SETTINGS_SECTIONS.filter((section) => section.id !== "account" || state.cloud);
  const current = sections.some((section) => section.id === activeSection) ? activeSection : "appearance";
  const currentSection = sections.find((section) => section.id === current) ?? sections[0];

  return (
    <div className="flex h-full flex-col">
      <HeaderBar
        title={
          <h1 className="text-title font-semibold tracking-[-0.015em]">
            {t("settings.title")}
          </h1>
        }
      />

      <Tabs
        orientation="vertical"
        value={current}
        onValueChange={(value) => {
          lastSection = value as SettingsSectionId;
          setActiveSection(lastSection);
          paneRef.current?.scrollTo({ top: 0 });
        }}
        className="min-h-0 flex-1 gap-0"
      >
        <TabsList
          variant="line"
          aria-label={t("settings.sections")}
          className="w-[224px] shrink-0 overflow-y-auto border-e border-border bg-sidebar/40 p-3"
        >
          {sections.map(({ id, label, icon: Icon }) => (
            <TabsTrigger key={id} value={id} variant="line" className="group gap-2.5 text-body font-normal data-[state=active]:font-medium">
              <Icon className="size-4 text-faint group-data-[state=active]:text-accent" />
              <span className="truncate">{t(label)}</span>
            </TabsTrigger>
          ))}
        </TabsList>

        {/*
          One section at a time. Each section brings its own <h2>; here it is the pane title,
          and the dividers that separated sections on the old single page are dropped.
        */}
        <div
          ref={paneRef}
          className="min-w-0 flex-1 overflow-y-auto [&_section]:border-t-0 [&_section]:pt-0 [&_section_h2]:text-display [&_section_h2]:font-semibold [&_section_h2]:tracking-[-0.02em] [&_section_h2]:text-foreground [&_section_h2]:normal-case"
        >
          <TabsContent
            value={current}
            aria-label={t(currentSection.label)}
            className="mx-auto flex max-w-[680px] flex-col gap-8 px-8 pt-6 pb-10 animate-view-enter"
          >
            {current === "account" && state.cloud && (
              <CloudAccountSection account={state.cloud} offline={state.offline} />
            )}
            {current === "appearance" && (
              <section>
                <h2 className="text-[11.5px] font-semibold uppercase tracking-wider text-[var(--accent)]">
                  {t("settings.appearance")}
                </h2>

                <div className="mt-4">
                  <div className="text-[13.5px] font-medium text-[var(--text-primary)]">{t("onboarding.theme")}</div>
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
                          {t(label)}
                        </button>
                      );
                    })}
                  </div>
                </div>

                <div className="mt-5 divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/60">
                  <SettingRow
                    title={t("settings.pureBlack")}
                    subtitle={t("settings.pureBlackHint")}
                  >
                    <ToggleSwitch
                      label={t("settings.pureBlack")}
                      checked={desktopPrefs.amoledBlack}
                      onChange={(amoledBlack) => updateDesktopPrefs({ amoledBlack })}
                    />
                  </SettingRow>
                  <SettingRow title={t("settings.appLanguage")} subtitle={t("settings.appLanguageHint")}>
                    <AppLanguageSelect />
                  </SettingRow>
                  <SettingRow
                    title={t("settings.showNovelUpdates")}
                    subtitle={t("settings.showNovelUpdatesHint")}
                  >
                    <ToggleSwitch
                      label={t("settings.showNovelUpdates")}
                      checked={desktopPrefs.showNovelUpdates}
                      onChange={(showNovelUpdates) => updateDesktopPrefs({ showNovelUpdates })}
                    />
                  </SettingRow>
                </div>

                <div className="mt-6">
                  <div className="text-[13.5px] font-medium text-[var(--text-primary)]">
                    {t("settings.colorPalette")}
                  </div>
                  <p className="mt-0.5 text-[12px] text-[var(--text-secondary)]">
                    {t("settings.colorPaletteHint")}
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
                            <span className="absolute end-1.5 top-1.5 flex h-4 w-4 items-center justify-center rounded-full bg-[var(--accent)] text-[var(--accent-fg)]">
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
                            {t(p.label)}
                          </span>
                        </button>
                      );
                    })}
                  </div>
                </div>
              </section>

            )}
            {current === "reader" && <ReaderDefaultsSection state={state} />}
            {current === "readAloud" && <ReadAloudSection state={state} />}
            {current === "library" && <LibraryUpdatesSection state={state} />}
            {current === "backup" && <BackupSection state={state} />}
            {current === "network" && (
              <section className="border-t border-[var(--border-hairline)] pt-6">
                <h2 className="text-[11.5px] font-semibold uppercase tracking-wider text-[var(--accent)]">
                  {t("settings.network")}
                </h2>

                <div className="mt-3 flex items-center justify-between gap-4 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/60 px-4 py-3.5">
                  <div className="flex items-center gap-3">
                    <WifiOff className="h-4 w-4 text-[var(--text-secondary)]" />
                    <div>
                      <div className="text-[13.5px] font-medium text-[var(--text-primary)]">
                        {t("settings.offlineMode")}
                      </div>
                      <div className="text-[12px] text-[var(--text-secondary)]">
                        {t("settings.offlineModeHint")}
                      </div>
                    </div>
                  </div>
                  <ToggleSwitch
                    label={t("settings.offlineMode")}
                    checked={state.offline}
                    onChange={(offline) => void rpc("offline", { offline }).catch(() => {})}
                  />
                </div>
              </section>

            )}
            {current === "privacy" && <PrivacySection state={state} />}
            {current === "github" && <GitHubSection offline={state.offline} />}
            {current === "storage" && <DataStorageSection />}
            {current === "tours" && <GuidedToursSection />}
            {current === "about" && (
              <section className="border-t border-[var(--border-hairline)] pt-6 pb-4">
                <h2 className="text-[11.5px] font-semibold uppercase tracking-wider text-[var(--accent)]">
                  {t("settings.about")}
                </h2>
                <div className="mt-3 divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/60">
                  <div className="flex flex-wrap items-center justify-between gap-4 px-4 py-3.5">
                    <div className="flex items-center gap-3">
                      <div className="flex h-9 w-9 shrink-0 items-center justify-center rounded-xl bg-[var(--accent-soft)] text-[var(--accent)]">
                        <BookOpen className="h-4 w-4" />
                      </div>
                      <div>
                        <div className="text-[13.5px] font-semibold text-[var(--text-primary)]">
                          {t("settings.appName")}
                        </div>
                        <div className="select-text text-[12px] text-[var(--text-secondary)] tabular-nums">
                          {appUpdate.version ? t("settings.versionNamed", { version: appUpdate.version }) : t("settings.versionUnavailable")}
                          {hostApi ? ` · ${t("settings.extensionsApi", { version: hostApi })}` : ""}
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
                        {t("settings.statistics")}
                      </button>
                      <button
                        type="button"
                        onClick={onOpenShortcuts}
                        className="inline-flex h-8 items-center gap-1.5 rounded-full border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3.5 text-[12px] font-medium text-[var(--text-primary)] transition-colors hover:border-[var(--accent)] hover:text-[var(--accent)]"
                      >
                        <Keyboard className="h-3.5 w-3.5" />
                        {t("settings.shortcuts")}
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
            )}
          </TabsContent>
        </div>
      </Tabs>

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
  const { t } = useI18n();
  const next = update.availableVersion;
  const channel = t(UPDATE_CHANNEL_INFO[update.channel].label);
  const skipped = Boolean(next) && next === skippedVersion;
  const status = (() => {
    if (!update.version) return t("settings.versionUnreadable");
    if (!update.canUpdate) return t("settings.cannotUpdate");
    if (update.error) return update.error;
    if (next && skipped) return t("settings.skippedAvailable", { version: next });
    if (next) return t("settings.readyToInstall", { version: next });
    if (update.phase === "checking") return t("settings.checkingUpdates");
    if (offline) return t("settings.offlineUpdates");
    if (update.phase === "current" && !update.channelPublished) {
      return t("settings.nothingPublished", { channel });
    }
    if (update.phase === "current") return t("settings.latestOnChannel", { channel });
    return t("settings.updatesFromChannel", { channel });
  })();

  return (
    <>
      <SettingRow
        title={t("settings.appUpdates")}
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
              {t("settings.whatsNew")}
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
              {t("settings.checkNow")}
            </button>
          )}
        </div>
      </SettingRow>
      <SettingRow
        title={t("settings.updateChannel")}
        subtitle={`${t(UPDATE_CHANNEL_INFO[update.channel].description)} ${t("settings.channelSteadier")}`}
      >
        <div
          role="radiogroup"
          aria-label={t("settings.updateChannel")}
          className="inline-flex shrink-0 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)] p-1"
        >
          {UPDATE_CHANNELS.map((option) => {
            const active = update.channel === option;
            return (
              <button
                key={option}
                type="button"
                role="radio"
                aria-checked={active}
                disabled={update.phase === "downloading" || update.phase === "installing"}
                onClick={() => onChannelChange(option)}
                className={`h-7 rounded-lg px-3 text-[12px] font-medium transition-colors disabled:opacity-50 ${
                  active
                    ? "bg-[var(--bg-elevated)] text-[var(--accent)] shadow-xs"
                    : "text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                }`}
              >
                {t(UPDATE_CHANNEL_INFO[option].label)}
              </button>
            );
          })}
        </div>
      </SettingRow>
      {skippedVersion && (
        <SettingRow
          title={t("settings.skippedVersion")}
          subtitle={t("settings.skippedVersionHint", { version: skippedVersion })}
        >
          <button
            type="button"
            onClick={() => onSkippedVersionChange("")}
            className="inline-flex h-8 shrink-0 items-center rounded-full border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3.5 text-[12px] font-medium text-[var(--text-primary)] transition-colors hover:border-[var(--accent)] hover:text-[var(--accent)]"
          >
            {t("settings.offerAgain")}
          </button>
        </SettingRow>
      )}
      <SettingRow
        title={t("settings.autoCheck")}
        subtitle={t("settings.autoCheckHint")}
      >
        <ToggleSwitch
          label={t("settings.autoCheck")}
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
  const { t } = useI18n();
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
        setLoadError(err instanceof Error ? err.message : String(err || translate("settings.storageUnreadable")));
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
        showToast(t("settings.coverCacheCleared"), "success");
      })
      .catch((err) => {
        showToast(err instanceof Error ? err.message : t("settings.coverCacheClearFailed"), "error");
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
          {t("settings.dataStorage")}
        </h2>
        <button
          type="button"
          disabled={loading}
          onClick={refresh}
          title={t("settings.recalculate")}
          aria-label={t("settings.recalculate")}
          className="inline-flex items-center gap-1 rounded-md px-2 py-0.5 text-[11.5px] text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-40"
        >
          <RefreshCw className={`h-3 w-3 ${loading ? "animate-spin" : ""}`} />
          {t("settings.refresh")}
        </button>
      </div>

      <div className="mt-3 divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/60">
        <div className="px-4 py-3.5">
          <div className="flex items-center justify-between text-[13px]">
            <span className="inline-flex items-center gap-2 font-medium text-[var(--text-primary)]">
              <HardDrive className="h-4 w-4 text-[var(--accent)]" />
              {t("settings.storageUsed")}
            </span>
            <span className="font-semibold tabular-nums text-[var(--text-primary)]">
              {info ? formatBytes(info.totalBytes) : loadError ? t("settings.unavailable") : "…"}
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
                {t("common.retry")}
              </button>
            </div>
          )}

          {info && (
            <>
              <div className="mt-2.5 flex h-2 w-full overflow-hidden rounded-full bg-[var(--bg-elevated)]">
                {dbPct > 0 && (
                  <div
                    style={{ width: `${dbPct}%`, backgroundColor: "var(--accent)" }}
                    title={t("settings.libraryDatabaseSize", { size: formatBytes(info.databaseBytes) })}
                  />
                )}
                {cachePct > 0 && (
                  <div
                    style={{ width: `${cachePct}%`, backgroundColor: "var(--premium-gold)" }}
                    title={t("settings.coverCacheSize", { size: formatBytes(info.coverCacheBytes) })}
                  />
                )}
                {extPct > 0 && (
                  <div
                    style={{ width: `${extPct}%`, backgroundColor: "var(--chart-extensions)" }}
                    title={t("settings.extensionsSize", { size: formatBytes(info.extensionsBytes) })}
                  />
                )}
              </div>

              <div className="mt-2.5 flex flex-wrap gap-x-4 gap-y-1 text-[11.5px] text-[var(--text-secondary)]">
                <span className="inline-flex items-center gap-1.5">
                  <span className="h-2 w-2 rounded-full bg-[var(--accent)]" />
                  {t("settings.database")}: <strong className="font-medium tabular-nums text-[var(--text-primary)]">{formatBytes(info.databaseBytes)}</strong>
                </span>
                <span className="inline-flex items-center gap-1.5">
                  <span className="h-2 w-2 rounded-full bg-[var(--premium-gold)]" />
                  {t("settings.coverCache")}: <strong className="font-medium tabular-nums text-[var(--text-primary)]">{formatBytes(info.coverCacheBytes)}</strong>
                </span>
                <span className="inline-flex items-center gap-1.5">
                  <span className="h-2 w-2 rounded-full" style={{ backgroundColor: "var(--chart-extensions)" }} />
                  {t("settings.extensions")}: <strong className="font-medium tabular-nums text-[var(--text-primary)]">{formatBytes(info.extensionsBytes)}</strong>
                </span>
              </div>

              <div className="mt-2 select-text truncate font-mono text-[11px] text-[var(--text-muted)]" title={info.dataDir}>
                {info.dataDir}
              </div>
            </>
          )}
        </div>

        <SettingRow
          title={t("settings.clearCoverCache")}
          subtitle={
            info
              ? t("settings.clearCoverCacheFiles", { count: info.coverCacheFiles, size: formatBytes(info.coverCacheBytes) })
              : t("settings.clearCoverCacheHint")
          }
        >
          <button
            type="button"
            disabled={clearing || !info || info.coverCacheBytes === 0}
            onClick={() => setConfirmClearCache(true)}
            className="inline-flex h-8 items-center gap-1.5 rounded-full border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3.5 text-[12px] font-medium text-[var(--text-primary)] transition-colors hover:border-[var(--danger)] hover:text-[var(--danger)] disabled:opacity-40"
          >
            <Trash2 className="h-3.5 w-3.5" />
            {clearing ? t("settings.clearing") : t("settings.clearCache")}
          </button>
        </SettingRow>

        <SettingRow
          title={t("settings.dataFolder")}
          subtitle={t("settings.dataFolderHint")}
        >
          <button
            type="button"
            disabled={!info}
            onClick={() => void openDataFolder().catch(() => {})}
            className="inline-flex h-8 items-center gap-1.5 rounded-full border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3.5 text-[12px] font-medium text-[var(--text-primary)] transition-colors hover:border-[var(--accent)] hover:text-[var(--accent)] disabled:opacity-40"
          >
            <FolderOpen className="h-3.5 w-3.5" />
            {t("settings.openFolder")}
          </button>
        </SettingRow>
      </div>

      {confirmClearCache && (
        <ConfirmDialog
          title={t("settings.clearCoversTitle")}
          message={t("settings.clearCoversMessage")}
          confirmLabel={t("settings.clearCache")}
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
  const { t } = useI18n();
  const settings = state.readerSettings;
  const [desktopPrefs, updateDesktopPrefs] = useDesktopPrefs();
  const patch = (change: Record<string, unknown>) =>
    void rpc("setReaderSettings", change).catch(() => {});

  return (
    <section className="border-t border-[var(--border-hairline)] pt-6">
      <h2 className="text-[11.5px] font-semibold uppercase tracking-wider text-[var(--accent)]">
        {t("settings.readerDefaults")}
      </h2>
      <p className="mt-1 text-[12px] text-[var(--text-secondary)]">
        {t("settings.readerDefaultsHint")}
      </p>

      <div className="mt-3 divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/60">
        <SettingRow title={t("settings.readerTheme")} subtitle={t("settings.readerThemeHint")}>
          <div className="flex items-center gap-1.5">
            <button
              type="button"
              aria-pressed={settings.colorTheme === null}
              onClick={() => patch({ colorTheme: "" })}
              className={`h-7 rounded-lg border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-2.5 text-[11.5px] font-medium ${
                settings.colorTheme === null ? "ring-2 ring-[var(--accent)]" : ""
              }`}
            >
              {t("settings.auto")}
            </button>
            {READER_THEME_SWATCHES.map((swatch) => (
              <button
                key={swatch.id}
                type="button"
                aria-pressed={settings.colorTheme === swatch.id}
                onClick={() => patch({ colorTheme: swatch.id })}
                style={{ backgroundColor: swatch.bg, color: swatch.fg }}
                className={`h-7 rounded-lg border border-black/15 px-2.5 text-[11.5px] font-medium ${
                  settings.colorTheme === swatch.id ? "ring-2 ring-[var(--accent)]" : ""
                }`}
              >
                {t(swatch.label)}
              </button>
            ))}
          </div>
        </SettingRow>

        <SettingRow title={t("settings.typeface")} subtitle={t("settings.typefaceHint")}>
          <div className="inline-flex rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-elevated)] p-0.5">
            {(
              [
                ["DEFAULT", t("settings.fontSans")],
                ["SERIF", t("settings.fontSerif")],
                ["MONOSPACE", t("settings.fontMono")],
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

        <SettingRow title={t("settings.readingWidth")} subtitle={t("settings.readingWidthHint")}>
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
                {t(READER_WIDTH_PX[preset].label)}
              </button>
            ))}
          </div>
        </SettingRow>

        <SettingRow title={t("settings.alignment")} subtitle={t("settings.alignmentHint")}>
          <div className="inline-flex items-center gap-1">
            {(
              [
                ["AUTO", t("settings.auto"), null],
                ["LEFT", t("settings.alignLeft"), AlignLeft],
                ["CENTER", t("settings.alignCenter"), AlignCenter],
                ["RIGHT", t("settings.alignRight"), AlignRight],
                ["JUSTIFY", t("settings.alignJustify"), AlignJustify],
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

        <SettingRow title={t("settings.fontSize")} subtitle={t("settings.fontSizeHint")}>
          <InlineStepper
            label={t("settings.fontSize")}
            value={`${settings.fontSize}px`}
            onDec={() => patch({ fontSize: Math.max(12, settings.fontSize - 1) })}
            onInc={() => patch({ fontSize: Math.min(32, settings.fontSize + 1) })}
          />
        </SettingRow>

        <SettingRow title={t("settings.lineHeight")} subtitle={t("settings.lineHeightHint")}>
          <InlineStepper
            label={t("settings.lineHeight")}
            value={(settings.lineHeightTimes10 / 10).toFixed(1)}
            onDec={() => patch({ lineHeightTimes10: Math.max(10, settings.lineHeightTimes10 - 1) })}
            onInc={() => patch({ lineHeightTimes10: Math.min(30, settings.lineHeightTimes10 + 1) })}
          />
        </SettingRow>

        <SettingRow title={t("settings.paragraphSpacing")} subtitle={t("settings.paragraphSpacingHint")}>
          <InlineStepper
            label={t("settings.paragraphSpacing")}
            value={`${settings.paragraphSpacing}px`}
            onDec={() => patch({ paragraphSpacing: Math.max(0, settings.paragraphSpacing - 2) })}
            onInc={() => patch({ paragraphSpacing: Math.min(32, settings.paragraphSpacing + 2) })}
          />
        </SettingRow>

        <SettingRow
          title={t("settings.autoMark")}
          subtitle={t("settings.autoMarkHint")}
        >
          <OptionSelect
            label={t("settings.autoMarkStrategy")}
            value={settings.markAsReadStrategy}
            onChange={(value) => patch({ markAsReadStrategy: value as MarkAsReadStrategy })}
            options={[
              { value: "PARAGRAPHS_FROM_END", label: t("settings.markNearEnd") },
              { value: "PERCENT", label: t("settings.markPercent") },
              { value: "AT_END", label: t("settings.markAtEnd") },
            ]}
          />
        </SettingRow>

        {settings.markAsReadStrategy === "PARAGRAPHS_FROM_END" && (
          <SettingRow
            title={t("settings.paragraphsFromEnd")}
            subtitle={t("settings.paragraphsFromEndHint")}
          >
            <InlineStepper
              label={t("settings.paragraphsFromEnd")}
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
          <SettingRow title={t("settings.readThreshold")} subtitle={t("settings.readThresholdHint")}>
            <InlineStepper
              label={t("settings.readThreshold")}
              value={`${settings.markAsReadThreshold}%`}
              onDec={() => patch({ markAsReadThreshold: Math.max(50, settings.markAsReadThreshold - 5) })}
              onInc={() => patch({ markAsReadThreshold: Math.min(100, settings.markAsReadThreshold + 5) })}
            />
          </SettingRow>
        )}

        <SettingRow
          title={t("settings.hideImages")}
          subtitle={t("settings.hideImagesHint")}
        >
          <ToggleSwitch
            label={t("settings.hideImages")}
            checked={settings.hideInlineImages}
            onChange={(hideInlineImages) => patch({ hideInlineImages })}
          />
        </SettingRow>

        <SettingRow
          title={
            <span className="inline-flex items-center gap-1.5">
              <Sparkles className="h-3.5 w-3.5 text-[var(--accent)]" />
              {t("settings.shimmer")}
            </span>
          }
          subtitle={t("settings.shimmerHint")}
        >
          <ToggleSwitch
            label={t("settings.shimmer")}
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
  const { t } = useI18n();
  return (
    <div className="flex items-center gap-1.5">
      <button
        type="button"
        aria-label={t("settings.decreaseNamed", { name: label })}
        onClick={onDec}
        className="flex h-7 w-7 items-center justify-center rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)] hover:bg-[var(--bg-surface-hover)]"
      >
        <Minus className="h-3 w-3" />
      </button>
      <span className="w-12 text-center text-[12.5px] font-medium tabular-nums">{value}</span>
      <button
        type="button"
        aria-label={t("settings.increaseNamed", { name: label })}
        onClick={onInc}
        className="flex h-7 w-7 items-center justify-center rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)] hover:bg-[var(--bg-surface-hover)]"
      >
        <Plus className="h-3 w-3" />
      </button>
    </div>
  );
}

/** On the hour, plus the stored time when it is not. Times show in the app language's format. */
function preferredTimes(current: number | null, lang: string): { minutes: number; label: string }[] {
  const minutes = Array.from({ length: 24 }, (_, hour) => hour * 60);
  if (current != null && !minutes.includes(current)) minutes.push(current);
  return minutes
    .sort((a, b) => a - b)
    .map((m) => ({
      minutes: m,
      label: new Date(2000, 0, 1, Math.floor(m / 60), m % 60).toLocaleTimeString(lang, { hour: "numeric", minute: "2-digit" }),
    }));
}

function LibraryUpdatesSection({ state }: { state: ReaderState }) {
  const { t, lang } = useI18n();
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
      showToast(typeof err === "string" ? err : t("settings.trayUnavailable"), "error");
    } finally {
      setSwitchingTray(false);
    }
  };
  const settings = state.libraryUpdateSettings;
  const save = (change: Partial<Omit<LibraryUpdateSettings, "nextAt">>) =>
    void rpc("setLibraryUpdateSettings", change).catch(() => {});
  const intervals = INTERVAL_HOURS.includes(settings.intervalHours)
    ? INTERVAL_HOURS
    : [...INTERVAL_HOURS, settings.intervalHours];

  return (
    <section className="border-t border-[var(--border-hairline)] pt-6">
      <h2 className="text-[11.5px] font-semibold uppercase tracking-wider text-[var(--accent)]">
        {t("settings.libraryUpdates")}
      </h2>
      <p className="mt-1 text-[12px] text-[var(--text-secondary)]">
        {t("settings.libraryUpdatesHint")}
      </p>

      <div className="mt-3 divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/60">
        <SettingRow title={t("settings.checkOnLaunch")} subtitle={t("settings.checkOnLaunchHint")}>
          <ToggleSwitch label={t("settings.checkOnLaunch")} checked={settings.updateOnLaunch} onChange={(v) => save({ updateOnLaunch: v })} />
        </SettingRow>
        <SettingRow title={t("settings.autoUpdates")} subtitle={t("settings.autoUpdatesHint")}>
          <ToggleSwitch label={t("settings.autoUpdates")} checked={settings.autoUpdate} onChange={(v) => save({ autoUpdate: v })} />
        </SettingRow>
        {settings.autoUpdate && (
          <>
            <SettingRow
              title={t("settings.frequency")}
              subtitle={
                settings.preferredMinutes == null
                  ? t("settings.frequencyIntervalHint")
                  : t("settings.frequencyTimeHint")
              }
            >
              <OptionSelect
                label={t("settings.frequencyAria")}
                value={String(settings.intervalHours)}
                onChange={(value) => save({ intervalHours: Number(value) })}
                options={intervals.map((hours) => ({ value: String(hours), label: intervalLabel(hours, t) }))}
              />
            </SettingRow>
            <SettingRow
              title={t("settings.preferredTime")}
              subtitle={
                settings.preferredMinutes == null
                  ? t("settings.preferredTimeAny")
                  : settings.intervalHours < 24
                    ? t("settings.preferredTimeRepeat")
                    : t("settings.preferredTimeDaily")
              }
            >
              <OptionSelect
                label={t("settings.preferredTimeAria")}
                value={settings.preferredMinutes == null ? "" : String(settings.preferredMinutes)}
                onChange={(value) => save({ preferredMinutes: value === "" ? null : Number(value) })}
                contentClassName="max-h-[min(320px,var(--radix-select-content-available-height))]"
                options={[
                  { value: "", label: t("settings.anyTime") },
                  ...preferredTimes(settings.preferredMinutes, lang).map((time) => ({
                    value: String(time.minutes),
                    label: time.label,
                  })),
                ]}
              />
            </SettingRow>
          </>
        )}
        <SettingRow title={t("settings.skipCompleted")} subtitle={t("settings.skipCompletedHint")}>
          <ToggleSwitch label={t("settings.skipCompleted")} checked={settings.skipCompleted} onChange={(v) => save({ skipCompleted: v })} />
        </SettingRow>
        <SettingRow
          title={t("settings.parallelChecks")}
          subtitle={t("settings.parallelChecksHint")}
        >
          <div role="group" aria-label={t("settings.parallelChecks")} className="inline-flex items-center gap-1">
            {[1, 2, 4, 6, 8].map((n) => {
              const selected = settings.concurrency === n;
              return (
                <button
                  key={n}
                  type="button"
                  aria-pressed={selected}
                  aria-label={t("settings.atOnce", { count: n })}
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
          title={t("settings.tray")}
          subtitle={t("settings.trayHint")}
        >
          <ToggleSwitch
            label={t("settings.tray")}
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
              {t("settings.lastUpdate")}
              {updateScopeSuffix(state.lastLibraryUpdate)}{" "}
              {new Date(state.lastLibraryUpdate.finishedAt).toLocaleString(lang)} ·{" "}
              {t("settings.newCount", { count: state.lastLibraryUpdate.newChapters })}
              {state.lastLibraryUpdate.errors > 0
                ? ` · ${t("settings.failedCount", { count: state.lastLibraryUpdate.errors })}`
                : ""}
              {state.lastLibraryUpdate.failed
                ? ` · ${t("settings.failed")}`
                : state.lastLibraryUpdate.cancelled
                  ? ` · ${t("settings.cancelled")}`
                  : ""}
            </span>
          )}
          {settings.nextAt != null && settings.nextAt > Date.now() && (
            <span>{t("settings.next", { time: new Date(settings.nextAt).toLocaleString(lang) })}</span>
          )}
        </div>
      )}
    </section>
  );
}
