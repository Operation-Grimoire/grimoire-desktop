import { useCallback, useEffect, useState } from "react";
import { isUpdateChannel, type UpdateChannel } from "./appUpdateChannel";
import type { MessageKey } from "../i18n/en.ts";
import { normalizeAppLocale, type AppLocalePref } from "../i18n/locales.ts";
import { normalizeContentLanguages } from "./extensionFilters";
import { normalizeCompletedTours } from "./guidedTours";
import { normalizeRecentSearches } from "./recentSearches";
import { type EnginePrefs, CLOUD_MODELS, CLOUD_RATES, clampPitch, normalizeVoiceMap, TTS_PITCH, TTS_RATE } from "./readAloudVoices";

export type ReaderWidthPreset = "NARROW" | "STANDARD" | "WIDE" | "FULL";
export type CardSizePreset = "COMPACT" | "COMFORTABLE" | "LARGE";

export const READER_WIDTH_PX: Record<ReaderWidthPreset, { px: number; label: MessageKey }> = {
  NARROW: { px: 580, label: "settings.widthNarrow" },
  STANDARD: { px: 700, label: "settings.widthStandard" },
  WIDE: { px: 860, label: "settings.widthWide" },
  FULL: { px: 1040, label: "settings.widthFull" },
};

export const CARD_SIZE_MIN_PX: Record<CardSizePreset, { px: number; label: MessageKey }> = {
  COMPACT: { px: 122, label: "cardSize.compact" },
  COMFORTABLE: { px: 146, label: "cardSize.default" },
  LARGE: { px: 178, label: "cardSize.large" },
};

export interface DesktopPrefs extends EnginePrefs {
  amoledBlack: boolean;
  readerWidth: ReaderWidthPreset;
  sidebarCompact: boolean;
  cardSize: CardSizePreset;
  showUnreadBadge: boolean;
  showDownloadedBadge: boolean;
  showRatingBadge: boolean;
  showLockedBadge: boolean;
  showEpubBadge: boolean;
  /** Library: show the All tab; when off, uncategorized books get their own tab. */
  showAllTab: boolean;
  /** Library: list books on unlocked hidden shelves under All too. */
  includeHiddenInAll: boolean;
  /** Library: count locked chapters in unread counts, totals and their sorts. */
  includeLockedInTotals: boolean;
  pinnedSources: string[];
  /** Browse's last searches across every source, newest first. Nothing is added while history is not recorded. */
  recentSearches: string[];
  /** Content languages (lowercase codes) that filter Extensions and Browse; empty means every language. */
  contentLanguages: string[];
  ttsRate: number;
  ttsPitch: number;
  /** Reads novels without a known language, and its own language until one is picked below. */
  ttsVoiceUri: string;
  /** Read-aloud voice by novel language code; "" is the system voice. */
  ttsVoiceByLanguage: Record<string, string>;
  /** Read-aloud continues into the next chapter. */
  ttsAutoAdvance: boolean;
  onboardingDismissed: boolean;
  /** One-time Grimoire Cloud sign-in intro dialog has appeared on this device (strictly device-local). */
  cloudIntroSeen: boolean;
  autoCheckAppUpdates: boolean;
  /** The app-update channel the user picked; null follows the running build's channel. */
  updateChannel: UpdateChannel | null;
  /** An available version the user chose to skip; it is not offered in the sidebar again. */
  skippedUpdateVersion: string;
  /** Guided tours finished or dismissed, by tour id, with the tour version that was seen. */
  completedTours: Record<string, number>;
  /** Closing the window hides it to the system tray, so scheduled updates continue. The shell is told at launch. */
  closeToTray: boolean;
  /** Browse results as a cover grid or a list, as Android's browse display mode. */
  browseView: "GRID" | "LIST";
  /** UI language: "system" follows the OS's preferred languages, as Android's App language. */
  appLocale: AppLocalePref;
  /** Show NovelUpdates in the sidebar and on novel detail pages. Off by default. */
  showNovelUpdates: boolean;
  /** Novel page: the NovelUpdates section is expanded. Collapsed by default so the chapter list stays in view. */
  novelUpdatesSectionOpen: boolean;
}

const PREFS_KEY = "grimoire.desktop-prefs";
export const PREFS_EVENT = "grimoire:desktop-prefs";
/** Used only when localStorage writes fail, so newly mounted views still match mounted ones. */
let memoryFallback: DesktopPrefs | null = null;

const DEFAULT_PREFS: DesktopPrefs = {
  amoledBlack: false,
  readerWidth: "STANDARD",
  sidebarCompact: false,
  cardSize: "COMFORTABLE",
  showUnreadBadge: true,
  showDownloadedBadge: true,
  showRatingBadge: true,
  showLockedBadge: true,
  showEpubBadge: true,
  showAllTab: true,
  includeHiddenInAll: false,
  includeLockedInTotals: false,
  pinnedSources: [],
  recentSearches: [],
  contentLanguages: [],
  ttsEngine: "system",
  cloudModel: "eleven_multilingual_v2",
  cloudRate: 1,
  cloudVoice: "",
  cloudVoices: {},
  ttsRate: TTS_RATE.default,
  ttsPitch: TTS_PITCH.default,
  ttsVoiceUri: "",
  ttsVoiceByLanguage: {},
  ttsAutoAdvance: true,
  onboardingDismissed: false,
  cloudIntroSeen: false,
  autoCheckAppUpdates: true,
  updateChannel: null,
  skippedUpdateVersion: "",
  completedTours: {},
  closeToTray: false,
  browseView: "GRID",
  appLocale: "system",
  showNovelUpdates: false,
  novelUpdatesSectionOpen: false,
};

export function readDesktopPrefs(): DesktopPrefs {
  if (memoryFallback) return memoryFallback;
  try {
    const raw: unknown = JSON.parse(localStorage.getItem(PREFS_KEY) ?? "{}");
    if (!raw || typeof raw !== "object") return DEFAULT_PREFS;
    const rec = raw as Record<string, unknown>;
    const readerWidth =
      typeof rec.readerWidth === "string" &&
      Object.prototype.hasOwnProperty.call(READER_WIDTH_PX, rec.readerWidth)
        ? (rec.readerWidth as ReaderWidthPreset)
        : DEFAULT_PREFS.readerWidth;
    const cardSize =
      typeof rec.cardSize === "string" &&
      Object.prototype.hasOwnProperty.call(CARD_SIZE_MIN_PX, rec.cardSize)
        ? (rec.cardSize as CardSizePreset)
        : DEFAULT_PREFS.cardSize;
    const pinnedSources = Array.isArray(rec.pinnedSources)
      ? rec.pinnedSources.filter((s): s is string => typeof s === "string")
      : [];
    const contentLanguages = normalizeContentLanguages(rec.contentLanguages);
    const ttsRate =
      typeof rec.ttsRate === "number" && Number.isFinite(rec.ttsRate) && rec.ttsRate >= TTS_RATE.min && rec.ttsRate <= TTS_RATE.max
        ? rec.ttsRate
        : DEFAULT_PREFS.ttsRate;
    return {
      amoledBlack: rec.amoledBlack === true,
      readerWidth,
      sidebarCompact: rec.sidebarCompact === true,
      cardSize,
      showUnreadBadge: rec.showUnreadBadge !== false,
      showDownloadedBadge: rec.showDownloadedBadge !== false,
      showRatingBadge: rec.showRatingBadge !== false,
      showLockedBadge: rec.showLockedBadge !== false,
      showEpubBadge: rec.showEpubBadge !== false,
      showAllTab: rec.showAllTab !== false,
      includeHiddenInAll: rec.includeHiddenInAll === true,
      includeLockedInTotals: rec.includeLockedInTotals === true,
      pinnedSources,
      recentSearches: normalizeRecentSearches(rec.recentSearches),
      contentLanguages,
      ttsEngine: rec.ttsEngine === "elevenLabs" ? "elevenLabs" : "system",
      cloudModel: typeof rec.cloudModel === "string" && Object.hasOwn(CLOUD_MODELS, rec.cloudModel)
        ? rec.cloudModel as EnginePrefs["cloudModel"] : DEFAULT_PREFS.cloudModel,
      cloudRate: typeof rec.cloudRate === "number" && CLOUD_RATES.includes(rec.cloudRate) ? rec.cloudRate : 1,
      cloudVoice: typeof rec.cloudVoice === "string" ? rec.cloudVoice : "",
      cloudVoices: normalizeVoiceMap(rec.cloudVoices),
      ttsRate,
      ttsPitch: clampPitch(rec.ttsPitch),
      ttsVoiceUri: typeof rec.ttsVoiceUri === "string" ? rec.ttsVoiceUri : "",
      ttsVoiceByLanguage: normalizeVoiceMap(rec.ttsVoiceByLanguage),
      ttsAutoAdvance: rec.ttsAutoAdvance !== false,
      onboardingDismissed: rec.onboardingDismissed === true,
      cloudIntroSeen: rec.cloudIntroSeen === true,
      autoCheckAppUpdates: rec.autoCheckAppUpdates !== false,
      updateChannel: isUpdateChannel(rec.updateChannel) ? rec.updateChannel : null,
      skippedUpdateVersion: typeof rec.skippedUpdateVersion === "string" ? rec.skippedUpdateVersion : "",
      completedTours: normalizeCompletedTours(rec.completedTours),
      closeToTray: rec.closeToTray === true,
      browseView: rec.browseView === "LIST" ? "LIST" : "GRID",
      appLocale: normalizeAppLocale(rec.appLocale),
      showNovelUpdates: rec.showNovelUpdates === true,
      novelUpdatesSectionOpen: rec.novelUpdatesSectionOpen === true,
    };
  } catch {
    return DEFAULT_PREFS;
  }
}

export function writeDesktopPrefs(patch: Partial<DesktopPrefs>): DesktopPrefs {
  const next = { ...readDesktopPrefs(), ...patch };
  try {
    localStorage.setItem(PREFS_KEY, JSON.stringify(next));
    memoryFallback = null;
  } catch {
    // Keep working in-memory if localStorage is unavailable or full.
    memoryFallback = next;
  }
  window.dispatchEvent(new CustomEvent<DesktopPrefs>(PREFS_EVENT, { detail: next }));
  return next;
}

export function useDesktopPrefs(): [DesktopPrefs, (patch: Partial<DesktopPrefs>) => void] {
  const [prefs, setPrefs] = useState<DesktopPrefs>(readDesktopPrefs);

  useEffect(() => {
    const onUpdate = (e: Event) => {
      const detail = (e as CustomEvent<DesktopPrefs>).detail;
      if (detail) setPrefs(detail);
    };
    window.addEventListener(PREFS_EVENT, onUpdate);
    return () => window.removeEventListener(PREFS_EVENT, onUpdate);
  }, []);

  const update = useCallback((patch: Partial<DesktopPrefs>) => {
    setPrefs(writeDesktopPrefs(patch));
  }, []);

  return [prefs, update];
}
