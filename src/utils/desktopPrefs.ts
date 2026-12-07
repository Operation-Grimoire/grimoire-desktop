import { useCallback, useEffect, useState } from "react";

export type ReaderWidthPreset = "NARROW" | "STANDARD" | "WIDE" | "FULL";

export const READER_WIDTH_PX: Record<ReaderWidthPreset, { px: number; label: string }> = {
  NARROW: { px: 580, label: "Narrow" },
  STANDARD: { px: 700, label: "Standard" },
  WIDE: { px: 860, label: "Wide" },
  FULL: { px: 1040, label: "Full" },
};

export interface DesktopPrefs {
  amoledBlack: boolean;
  readerWidth: ReaderWidthPreset;
  sidebarCompact: boolean;
}

const PREFS_KEY = "grimoire.desktop-prefs";
const PREFS_EVENT = "grimoire:desktop-prefs";

const DEFAULT_PREFS: DesktopPrefs = {
  amoledBlack: false,
  readerWidth: "STANDARD",
  sidebarCompact: false,
};

export function readDesktopPrefs(): DesktopPrefs {
  try {
    const raw: unknown = JSON.parse(localStorage.getItem(PREFS_KEY) ?? "{}");
    if (!raw || typeof raw !== "object") return DEFAULT_PREFS;
    const rec = raw as Record<string, unknown>;
    const readerWidth =
      typeof rec.readerWidth === "string" &&
      Object.prototype.hasOwnProperty.call(READER_WIDTH_PX, rec.readerWidth)
        ? (rec.readerWidth as ReaderWidthPreset)
        : DEFAULT_PREFS.readerWidth;
    return {
      amoledBlack: rec.amoledBlack === true,
      readerWidth,
      sidebarCompact: rec.sidebarCompact === true,
    };
  } catch {
    return DEFAULT_PREFS;
  }
}

export function writeDesktopPrefs(patch: Partial<DesktopPrefs>): DesktopPrefs {
  const next = { ...readDesktopPrefs(), ...patch };
  try {
    localStorage.setItem(PREFS_KEY, JSON.stringify(next));
  } catch {
    // Keep working in-memory if localStorage is unavailable.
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
