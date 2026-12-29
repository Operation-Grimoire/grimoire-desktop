import { useCallback, useEffect, useRef, useState } from "react";
import { Button } from "@/components/ui/button";
import { IconButton } from "@/components/ui/icon-button";
import { Tabs, TabsContent, TabsList, TabsTrigger } from "@/components/ui/tabs";
import { ToggleGroup, ToggleGroupItem } from "@/components/ui/toggle-group";
import { Tooltip, TooltipContent, TooltipTrigger } from "@/components/ui/tooltip";
import { OptionSelect } from "../components/OptionSelect";
import {
  AlignCenter,
  AlignJustify,
  AlignLeft,
  AlignRight,
  ArchiveRestore,
  AudioLines,
  BookOpenText,
  Github,
  HardDrive,
  Info,
  LifeBuoy,
  Minus,
  Palette,
  Plus,
  RefreshCw,
  ShieldCheck,
  UserRound,
  Wifi,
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
import { AppLogo } from "../components/AppLogo";
import { AppUpdateButton } from "../components/AppUpdateButton";
import { HeaderBar } from "../components/HeaderBar";
import { PrivacySection, GitHubSection } from "../components/SystemSettings";
import { BackupSection } from "../components/BackupSection";
import { extensionOffersLocked } from "../utils/extensionFilters";
import { CloudAccountSection } from "../components/CloudAccountSection";
import { ReadAloudSection } from "../components/ReadAloudSection";
import { SettingGroup, SettingRow, SettingsPage, SwitchRow } from "../components/SettingRow";
import { TaskDetails } from "../components/TaskDetails";
import { LibraryStatsModal } from "../components/LibraryStatsModal";
import { GuidedToursSection } from "../components/GuidedToursSection";
import { ConfirmDialog } from "../components/ConfirmDialog";
import { scrollY } from "../components/page";
import { useToast } from "../components/Toast";
import { formatCount, formatDateTime, isolateLtr } from "../utils/format";
import { libraryUpdateResult, updateScopeSuffix } from "../utils/taskLog";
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
const SETTINGS_SECTIONS: { id: SettingsSectionId; label: MessageKey; icon: typeof Info }[] = [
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

const THEME_MODES: { id: ThemeMode; label: MessageKey }[] = [
  { id: "SYSTEM", label: "theme.system" },
  { id: "LIGHT", label: "theme.light" },
  { id: "DARK", label: "theme.dark" },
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
  onOpenShortcuts,
  requestedSection,
  onConsumeRequestedSection,
}: {
  state: ReaderState;
  appUpdate: AppUpdate;
  resolvedDark: boolean;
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
        className="@container/panes min-h-0 flex-1 gap-0"
      >
        <TabsList
          variant="line"
          aria-label={t("settings.sections")}
          className={`w-[252px] shrink-0 @max-[620px]/panes:w-[192px] ${scrollY} p-3`}
        >
          {sections.map(({ id, label, icon: Icon }) => (
            <TabsTrigger
              key={id}
              value={id}
              variant="line"
              className="group min-h-8 shrink-0 gap-2.5 py-1 text-start text-body whitespace-normal data-[orientation=vertical]:h-auto"
            >
              <Icon className="size-4 text-faint group-data-[state=active]:text-accent" />
              <span className="wrap-anywhere">{t(label)}</span>
            </TabsTrigger>
          ))}
        </TabsList>

        <div ref={paneRef} className={`min-w-0 flex-1 ${scrollY}`}>
          <TabsContent
            value={current}
            aria-label={t(currentSection.label)}
            className="mx-auto max-w-[680px] px-8 pt-6 pb-10 animate-view-enter @max-[620px]/panes:px-6"
          >
            {current === "account" && state.cloud && (
              <CloudAccountSection account={state.cloud} offline={state.offline} offersLocked={extensionOffersLocked(state)} />
            )}
            {current === "appearance" && (
              <SettingsPage title={t("settings.appearance")}>
                <SettingGroup>
                  <SettingRow title={t("onboarding.theme")}>
                    <ToggleGroup
                      type="single"
                      aria-label={t("onboarding.theme")}
                      value={appearance.themeMode}
                      onValueChange={(themeMode) =>
                        themeMode && void rpc("setThemeMode", { themeMode }).catch(() => {})
                      }
                    >
                      {THEME_MODES.map(({ id, label }) => (
                        <ToggleGroupItem key={id} value={id}>
                          {t(label)}
                        </ToggleGroupItem>
                      ))}
                    </ToggleGroup>
                  </SettingRow>
                  <SwitchRow
                    title={t("settings.pureBlack")}
                    checked={desktopPrefs.amoledBlack}
                    onChange={(amoledBlack) => updateDesktopPrefs({ amoledBlack })}
                  />
                  <SettingRow title={t("settings.appLanguage")}>
                    <AppLanguageSelect />
                  </SettingRow>
                  <SwitchRow
                    title={t("settings.showNovelUpdates")}
                    hint={t("settings.showNovelUpdatesHint")}
                    checked={desktopPrefs.showNovelUpdates}
                    onChange={(showNovelUpdates) => updateDesktopPrefs({ showNovelUpdates })}
                  />
                </SettingGroup>

                <SettingGroup title={t("settings.colorPalette")}>
                  <div className="@container -mx-3">
                    <div className="grid grid-cols-3 gap-1 @min-[360px]:grid-cols-4 @min-[540px]:grid-cols-7">
                      {PALETTES.map((p) => (
                        <button
                          key={p.id}
                          type="button"
                          aria-pressed={appearance.colorTheme === p.id}
                          onClick={() => void rpc("setColorTheme", { colorTheme: p.id }).catch(() => {})}
                          className="flex cursor-default flex-col items-center gap-2 rounded-surface px-2 py-3 transition-colors hover:bg-highlight aria-pressed:bg-accent-soft aria-pressed:ring-1 aria-pressed:ring-accent aria-pressed:ring-inset"
                        >
                          <span className="flex items-center -space-x-1.5">
                            {(resolvedDark ? p.darkDots : p.lightDots).map((hex) => (
                              <span
                                key={hex}
                                className="size-5 rounded-full ring-1 ring-black/25"
                                style={{ backgroundColor: hex }}
                              />
                            ))}
                          </span>
                          <span className="text-meta font-medium text-foreground">{t(p.label)}</span>
                        </button>
                      ))}
                    </div>
                  </div>
                </SettingGroup>
              </SettingsPage>
            )}
            {current === "reader" && <ReaderDefaultsSection state={state} />}
            {current === "readAloud" && <ReadAloudSection state={state} />}
            {current === "library" && <LibraryUpdatesSection state={state} />}
            {current === "backup" && <BackupSection state={state} />}
            {current === "network" && (
              <SettingsPage title={t("settings.network")}>
                <SettingGroup>
                  <SwitchRow
                    title={t("settings.offlineMode")}
                    hint={t("settings.offlineModeHint")}
                    checked={state.offline}
                    onChange={(offline) => void rpc("offline", { offline }).catch(() => {})}
                  />
                </SettingGroup>
              </SettingsPage>
            )}
            {current === "privacy" && <PrivacySection state={state} />}
            {current === "github" && <GitHubSection offline={state.offline} />}
            {current === "storage" && <DataStorageSection />}
            {current === "tours" && <GuidedToursSection />}
            {current === "about" && (
              <SettingsPage title={t("settings.about")}>
                <SettingGroup>
                  <SettingRow
                    leading={<AppLogo size="md" />}
                    title={t("settings.appName")}
                    subtitle={
                      <span className="select-text tabular-nums">
                        {appUpdate.version
                          ? t("settings.versionNamed", { version: isolateLtr(appUpdate.version) })
                          : t("settings.versionUnavailable")}
                      </span>
                    }
                  >
                    <div className="flex items-center gap-2">
                      <Button onClick={() => setShowStats(true)}>{t("settings.statistics")}</Button>
                      <Button onClick={onOpenShortcuts}>{t("settings.shortcuts")}</Button>
                    </div>
                  </SettingRow>
                  <AppUpdateRows
                    update={appUpdate}
                    offline={state.offline}
                    autoCheck={desktopPrefs.autoCheckAppUpdates}
                    onAutoCheckChange={(autoCheckAppUpdates) => updateDesktopPrefs({ autoCheckAppUpdates })}
                    skippedVersion={desktopPrefs.skippedUpdateVersion}
                    onSkippedVersionChange={(skippedUpdateVersion) => updateDesktopPrefs({ skippedUpdateVersion })}
                    onChannelChange={(updateChannel) => updateDesktopPrefs({ updateChannel })}
                  />
                </SettingGroup>
              </SettingsPage>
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
    if (next && skipped) return t("settings.skippedAvailable", { version: isolateLtr(next) });
    if (next) return t("settings.readyToInstall", { version: isolateLtr(next) });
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
          <span role="status" className={update.error ? "text-destructive" : undefined}>
            {status}
          </span>
        }
      >
        <div className="flex flex-wrap items-center gap-2">
          {next && (
            <Button variant="ghost" onClick={() => void openExternalUrl(releaseNotesUrl(next)).catch(() => {})}>
              {t("settings.whatsNew")}
            </Button>
          )}
          {next ? (
            <AppUpdateButton update={update} variant="pill" />
          ) : (
            <Button
              disabled={!update.canUpdate || offline || update.phase === "checking"}
              onClick={() => void update.check()}
            >
              {t("settings.checkNow")}
            </Button>
          )}
        </div>
      </SettingRow>
      {skippedVersion && (
        <SettingRow title={t("settings.skippedVersion")} subtitle={<bdi dir="ltr">{skippedVersion}</bdi>}>
          <Button onClick={() => onSkippedVersionChange("")}>{t("settings.offerAgain")}</Button>
        </SettingRow>
      )}
      <SwitchRow
        title={t("settings.autoCheck")}
        hint={t("settings.autoCheckHint")}
        checked={autoCheck}
        onChange={onAutoCheckChange}
      />
      <SettingRow
        title={t("settings.updateChannel")}
        hint={`${t(UPDATE_CHANNEL_INFO[update.channel].description)} ${t("settings.channelSteadier")}`}
      >
        <ToggleGroup
          type="single"
          aria-label={t("settings.updateChannel")}
          value={update.channel}
          disabled={update.phase === "downloading" || update.phase === "installing"}
          onValueChange={(next) => next && onChannelChange(next as UpdateChannel)}
        >
          {UPDATE_CHANNELS.map((option) => (
            <ToggleGroupItem key={option} value={option}>
              {t(UPDATE_CHANNEL_INFO[option].label)}
            </ToggleGroupItem>
          ))}
        </ToggleGroup>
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
  return `${formatCount(Number(value.toFixed(value >= 10 || idx === 0 ? 0 : 1)))} ${units[idx]}`;
}

export function DataStorageSection() {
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

  const size = (bytes: number | undefined) => (
    <span className="text-body text-muted-foreground tabular-nums">
      {bytes == null ? (loadError ? t("settings.unavailable") : "…") : <bdi dir="ltr" title={`${formatCount(bytes)} B`}>{formatBytes(bytes)}</bdi>}
    </span>
  );

  return (
    <SettingsPage title={t("settings.dataStorage")}>
      <SettingGroup>
        {loadError && !info && (
          <div role="alert" className="mb-2 flex items-center justify-between gap-3 text-body text-destructive">
            <span className="min-w-0">{loadError}</span>
            <Button disabled={loading} onClick={refresh}>
              {t("common.retry")}
            </Button>
          </div>
        )}
        <SettingRow title={t("nav.library")}>{size(info?.databaseBytes)}</SettingRow>
        <SettingRow title={t("settings.importedBooks")}>{size(info?.importedBooksBytes)}</SettingRow>
        <SettingRow title={t("settings.extensions")}>{size(info?.extensionsBytes)}</SettingRow>
        <SettingRow title={t("settings.coverCache")}>
          <div className="flex items-center gap-3">
            {size(info?.coverCacheBytes)}
            <Button disabled={clearing || !info || info.coverCacheBytes === 0} onClick={() => setConfirmClearCache(true)}>
              {clearing ? t("settings.clearing") : t("settings.clearCache")}
            </Button>
          </div>
        </SettingRow>
        {info && info.otherBytes > 0 && (
          <SettingRow title={t("settings.otherData")}>{size(info.otherBytes)}</SettingRow>
        )}
        <SettingRow title={t("settings.storageUsed")}>{size(info?.totalBytes)}</SettingRow>
        <SettingRow
          title={t("settings.dataFolder")}
          subtitle={info && <bdi dir="ltr" className="font-mono break-all select-text">{info.dataDir}</bdi>}
        >
          <Button disabled={!info} onClick={() => void openDataFolder().catch(() => {})}>
            {t("settings.openFolder")}
          </Button>
        </SettingRow>
      </SettingGroup>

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
    </SettingsPage>
  );
}

const TYPEFACES: { value: ReaderFont; label: MessageKey }[] = [
  { value: "DEFAULT", label: "settings.fontSans" },
  { value: "SERIF", label: "settings.fontSerif" },
  { value: "MONOSPACE", label: "settings.fontMono" },
];

const ALIGNMENTS: { value: ReaderTextAlign; label: MessageKey; icon?: typeof AlignLeft }[] = [
  { value: "AUTO", label: "settings.auto" },
  { value: "LEFT", label: "settings.alignLeft", icon: AlignLeft },
  { value: "CENTER", label: "settings.alignCenter", icon: AlignCenter },
  { value: "RIGHT", label: "settings.alignRight", icon: AlignRight },
  { value: "JUSTIFY", label: "settings.alignJustify", icon: AlignJustify },
];

const swatchClass =
  "h-8 cursor-default rounded-control border border-border-strong px-2.5 text-meta font-medium aria-pressed:ring-2 aria-pressed:ring-accent";

function ReaderDefaultsSection({ state }: { state: ReaderState }) {
  const { t } = useI18n();
  const settings = state.readerSettings;
  const [desktopPrefs, updateDesktopPrefs] = useDesktopPrefs();
  const patch = (change: Record<string, unknown>) =>
    void rpc("setReaderSettings", change).catch(() => {});

  return (
    <SettingsPage title={t("settings.readerDefaults")}>
      <SettingGroup>
        <SettingRow title={t("settings.readerTheme")} hint={t("settings.readerThemeHint")}>
          <div role="group" aria-label={t("settings.readerTheme")} className="flex flex-wrap items-center gap-1.5">
            <button
              type="button"
              aria-pressed={settings.colorTheme === null}
              onClick={() => patch({ colorTheme: "" })}
              className={swatchClass}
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
                className={swatchClass}
              >
                {t(swatch.label)}
              </button>
            ))}
          </div>
        </SettingRow>

        <SettingRow title={t("settings.typeface")}>
          <ToggleGroup
            type="single"
            aria-label={t("settings.typeface")}
            value={settings.font}
            onValueChange={(font) => font && patch({ font })}
          >
            {TYPEFACES.map(({ value, label }) => (
              <ToggleGroupItem key={value} value={value}>
                {t(label)}
              </ToggleGroupItem>
            ))}
          </ToggleGroup>
        </SettingRow>

        <SettingRow title={t("settings.readingWidth")}>
          <ToggleGroup
            type="single"
            aria-label={t("settings.readingWidth")}
            value={desktopPrefs.readerWidth}
            onValueChange={(width) => width && updateDesktopPrefs({ readerWidth: width as ReaderWidthPreset })}
          >
            {(Object.keys(READER_WIDTH_PX) as ReaderWidthPreset[]).map((preset) => (
              <ToggleGroupItem key={preset} value={preset}>
                {t(READER_WIDTH_PX[preset].label)}
              </ToggleGroupItem>
            ))}
          </ToggleGroup>
        </SettingRow>

        <SettingRow title={t("settings.alignment")} hint={t("settings.alignmentHint")}>
          <ToggleGroup
            type="single"
            aria-label={t("settings.alignment")}
            value={settings.textAlign}
            onValueChange={(textAlign) => textAlign && patch({ textAlign })}
          >
            {ALIGNMENTS.map(({ value, label, icon: Icon }) =>
              Icon ? (
                <Tooltip key={value}>
                  <TooltipTrigger asChild>
                    <span className="flex h-full">
                      <ToggleGroupItem value={value} aria-label={t(label)}>
                        <Icon />
                      </ToggleGroupItem>
                    </span>
                  </TooltipTrigger>
                  <TooltipContent>{t(label)}</TooltipContent>
                </Tooltip>
              ) : (
                <ToggleGroupItem key={value} value={value}>
                  {t(label)}
                </ToggleGroupItem>
              ),
            )}
          </ToggleGroup>
        </SettingRow>

        <SettingRow title={t("settings.fontSize")}>
          <InlineStepper
            label={t("settings.fontSize")}
            value={`${settings.fontSize}px`}
            onDec={() => patch({ fontSize: Math.max(12, settings.fontSize - 1) })}
            onInc={() => patch({ fontSize: Math.min(32, settings.fontSize + 1) })}
          />
        </SettingRow>

        <SettingRow title={t("settings.lineHeight")}>
          <InlineStepper
            label={t("settings.lineHeight")}
            value={(settings.lineHeightTimes10 / 10).toFixed(1)}
            onDec={() => patch({ lineHeightTimes10: Math.max(10, settings.lineHeightTimes10 - 1) })}
            onInc={() => patch({ lineHeightTimes10: Math.min(30, settings.lineHeightTimes10 + 1) })}
          />
        </SettingRow>

        <SettingRow title={t("settings.paragraphSpacing")}>
          <InlineStepper
            label={t("settings.paragraphSpacing")}
            value={`${settings.paragraphSpacing}px`}
            onDec={() => patch({ paragraphSpacing: Math.max(0, settings.paragraphSpacing - 2) })}
            onInc={() => patch({ paragraphSpacing: Math.min(32, settings.paragraphSpacing + 2) })}
          />
        </SettingRow>
      </SettingGroup>

      <SettingGroup>
        <SettingRow title={t("settings.autoMark")}>
          <OptionSelect
            label={t("settings.autoMark")}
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
          <SettingRow title={t("settings.paragraphsFromEnd")} hint={t("settings.paragraphsFromEndHint")}>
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
          <SettingRow title={t("settings.readThreshold")} hint={t("settings.readThresholdHint")}>
            <InlineStepper
              label={t("settings.readThreshold")}
              value={`${settings.markAsReadThreshold}%`}
              onDec={() => patch({ markAsReadThreshold: Math.max(50, settings.markAsReadThreshold - 5) })}
              onInc={() => patch({ markAsReadThreshold: Math.min(100, settings.markAsReadThreshold + 5) })}
            />
          </SettingRow>
        )}

        <SwitchRow
          title={t("settings.hideImages")}
          hint={t("settings.hideImagesHint")}
          checked={settings.hideInlineImages}
          onChange={(hideInlineImages) => patch({ hideInlineImages })}
        />
        <SwitchRow
          title={t("settings.shimmer")}
          hint={t("settings.shimmerHint")}
          checked={settings.grimoireEasterEgg}
          onChange={(grimoireEasterEgg) => patch({ grimoireEasterEgg })}
        />
      </SettingGroup>
    </SettingsPage>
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
    <div className="flex items-center gap-0.5">
      <IconButton label={t("settings.decreaseNamed", { name: label })} onClick={onDec}>
        <Minus />
      </IconButton>
      <span className="w-12 text-center text-body tabular-nums">{value}</span>
      <IconButton label={t("settings.increaseNamed", { name: label })} onClick={onInc}>
        <Plus />
      </IconButton>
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

  const lastRun = state.lastLibraryUpdate;
  return (
    <SettingsPage title={t("settings.libraryUpdates")}>
      <SettingGroup>
        <SwitchRow
          title={t("settings.checkOnLaunch")}
          checked={settings.updateOnLaunch}
          onChange={(v) => save({ updateOnLaunch: v })}
        />
        <SwitchRow
          title={t("settings.autoUpdates")}
          hint={t("settings.libraryUpdatesHint")}
          subtitle={
            settings.nextAt != null &&
            settings.nextAt > Date.now() &&
            t("settings.next", { time: formatDateTime(settings.nextAt) })
          }
          checked={settings.autoUpdate}
          onChange={(v) => save({ autoUpdate: v })}
        />
        {settings.autoUpdate && (
          <>
            <SettingRow title={t("settings.frequency")}>
              <OptionSelect
                label={t("settings.frequencyAria")}
                value={String(settings.intervalHours)}
                onChange={(value) => save({ intervalHours: Number(value) })}
                options={intervals.map((hours) => ({ value: String(hours), label: intervalLabel(hours, t) }))}
              />
            </SettingRow>
            <SettingRow title={t("settings.preferredTime")}>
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
        <SwitchRow
          title={t("settings.skipCompleted")}
          checked={settings.skipCompleted}
          onChange={(v) => save({ skipCompleted: v })}
        />
        <SettingRow title={t("settings.parallelChecks")} hint={t("settings.parallelChecksHint")}>
          <ToggleGroup
            type="single"
            aria-label={t("settings.parallelChecks")}
            value={String(settings.concurrency)}
            onValueChange={(n) => n && save({ concurrency: Number(n) })}
          >
            {[1, 2, 4, 6, 8].map((n) => (
              <ToggleGroupItem
                key={n}
                value={String(n)}
                aria-label={t("settings.atOnce", { count: n })}
                className="tabular-nums"
              >
                {n}
              </ToggleGroupItem>
            ))}
          </ToggleGroup>
        </SettingRow>
        <SwitchRow
          title={t("settings.tray")}
          hint={t("settings.trayHint")}
          checked={desktopPrefs.closeToTray}
          onChange={(on) => void toggleTray(on)}
        />
      </SettingGroup>

      {lastRun && (
        <SettingGroup>
          <SettingRow
            title={
              <span>
                {t("settings.lastUpdate")}
                {updateScopeSuffix(lastRun)}
              </span>
            }
            subtitle={<TaskDetails {...libraryUpdateResult(lastRun)} />}
          >
            <span className="text-meta text-muted-foreground tabular-nums">
              {formatDateTime(lastRun.finishedAt)}
            </span>
          </SettingRow>
        </SettingGroup>
      )}
    </SettingsPage>
  );
}
